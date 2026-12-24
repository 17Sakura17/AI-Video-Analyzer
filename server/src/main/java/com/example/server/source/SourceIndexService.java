package com.example.server.source;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.SourcePlan;
import com.example.server.utils.EmbeddingUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Materializes authorized online evidence (title, description and each comment) as independent
 * Qdrant points. It only consumes {@link SourceEvidence}, so it is independent of the platform
 * that produced the snapshot.
 */
@Service
public class SourceIndexService {
    private static final Logger log = LoggerFactory.getLogger(SourceIndexService.class);
    private static final int BATCH_SIZE = 16;
    private static final int MAX_CONTENT_CHARS = 2000;
    private static final Set<SourceType> ONLINE_TYPES = EnumSet.of(
            SourceType.TITLE, SourceType.DESCRIPTION, SourceType.COMMENT);

    private final ApprovedSources approved;
    private final EmbeddingUtils embeddings;
    private final QdrantVectorStore vectors;
    private final AgentTelemetry telemetry;
    private final JdbcTemplate db;

    public SourceIndexService(ApprovedSources approved, EmbeddingUtils embeddings,
                              QdrantVectorStore vectors, AgentTelemetry telemetry, JdbcTemplate db) {
        this.approved = approved;
        this.embeddings = embeddings;
        this.vectors = vectors;
        this.telemetry = telemetry;
        this.db = db;
    }

    /**
     * Runs after the snapshot transaction commits, so imports and refreshes become searchable
     * without a manual script or a prior query.
     */
    @TransactionalEventListener
    public void onSnapshotChanged(ApprovedSources.Changed event) {
        try {
            indexMedia(event.mediaId());
        } catch (RuntimeException e) {
            log.warn("source_auto_index_deferred mediaId={} type={}", event.mediaId(), e.getClass().getSimpleName());
        }
    }

    /** Repairs missed events, permission changes and late writes; idempotent and incremental. */
    @Scheduled(fixedDelayString = "${rag.source-index-refill-ms:60000}")
    public void refill() {
        if (!vectors.enabled()) return;
        try {
            long cutoff = System.currentTimeMillis() - OnlineSourceStore.TTL;
            List<Long> ids = db.queryForList("""
                    SELECT media_id FROM online_video_sources
                    WHERE status='OK' AND fetched_at_ms>?
                    ORDER BY fetched_at_ms DESC LIMIT 500
                    """, Long.class, cutoff);
            for (Long id : ids) {
                try {
                    indexMedia(id);
                } catch (RuntimeException e) {
                    log.warn("source_index_refill_skipped mediaId={} type={}", id, e.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException e) {
            log.warn("source_index_refill_deferred", e);
        }
    }

    /** Index every currently authorized online source of one media. */
    public int indexMedia(long mediaId) {
        if (!vectors.enabled()) return 0;
        ApprovedSources.Snapshot snapshot = approved.read(mediaId, new SourcePlan(ONLINE_TYPES, false));
        if (snapshot.version().isEmpty()) return 0;
        int indexed = 0;
        for (String grant : snapshot.version().split(",")) {
            if (grant.isBlank()) continue;
            SourceType type = SourceType.valueOf(grant.substring(grant.lastIndexOf(':') + 1));
            List<SourceEvidence> items = snapshot.items().stream()
                    .filter(item -> item.sourceType() == type)
                    .toList();
            indexed += ensureIndexed(mediaId, grant, items);
        }
        return indexed;
    }

    /** Embed only the points missing for this grant; existing points are left untouched. */
    public int ensureIndexed(Long mediaId, String grant, List<SourceEvidence> items) {
        if (!vectors.enabled() || items.isEmpty()) return 0;
        Set<String> existing = indexedIds(mediaId, grant);
        List<SourceEvidence> missing = items.stream()
                .filter(item -> !existing.contains(item.evidenceId()))
                .toList();
        int indexed = 0;
        for (int start = 0; start < missing.size(); start += BATCH_SIZE) {
            List<SourceEvidence> batch = missing.subList(start, Math.min(missing.size(), start + BATCH_SIZE));
            List<String> texts = batch.stream()
                    .map(item -> item.content().substring(0, Math.min(MAX_CONTENT_CHARS, item.content().length())))
                    .toList();
            List<List<Double>> values = embeddings.embedBatch(texts);
            if (values.size() != batch.size()) throw new IllegalStateException("来源向量数量不匹配");
            vectors.upsertSources(grant, List.copyOf(batch), values);
            indexed += batch.size();
        }
        if (indexed > 0) telemetry.incrementCurrent("sourceVectorsIndexed", indexed);
        return indexed;
    }

    private Set<String> indexedIds(Long mediaId, String grant) {
        try {
            return vectors.sourcePointIds(mediaId, grant);
        } catch (RuntimeException e) {
            // Missing collection or a transient Qdrant error: upsert below recreates what it needs.
            return Set.of();
        }
    }
}
