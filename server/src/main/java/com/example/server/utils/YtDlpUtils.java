package com.example.server.utils;

import com.example.server.source.BilibiliMetadata;
import com.example.server.source.YouTubeLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class YtDlpUtils {

    private static final Logger log = LoggerFactory.getLogger(YtDlpUtils.class);

    /** yt-dlp 的进度行，形如 {@code [download]  58.1% of   11.17MiB at  164KiB/s ETA 00:29}。 */
    private static final Pattern DOWNLOAD_PROGRESS = Pattern.compile("^\\[download]\\s+[\\d.]+% of ");

    private final String ytDlpPath;
    private final String ffmpegDir;
    private final String cookiesFile;
    private final String cookiesFromBrowser;
    private final String nodePath;
    private final String youtubeProxy;

    public YtDlpUtils(@Value("${tool.ytdlp.path}") String ytDlpPath,
                      @Value("${tool.ffmpeg.dir}") String ffmpegDir,
                      @Value("${tool.ytdlp.cookies:}") String cookiesFile,
                      @Value("${tool.ytdlp.cookies-from-browser:}") String cookiesFromBrowser,
                      @Value("${tool.ytdlp.node-path:}") String nodePath,
                      @Value("${youtube.http-proxy:}") String youtubeProxy) {
        this.ytDlpPath = ytDlpPath;
        this.ffmpegDir = ffmpegDir;
        this.cookiesFile = cookiesFile;
        this.cookiesFromBrowser = cookiesFromBrowser;
        this.nodePath = nodePath.trim();
        this.youtubeProxy = youtubeProxy == null ? "" : youtubeProxy.trim();
    }

    public File downloadVideo(String url) throws Exception {
        validatePublicHttpUrl(url);
        Path outputPath = Path.of(System.getProperty("java.io.tmpdir"), UUID.randomUUID() + ".mp4");
        List<String> command = downloadCommand(url, outputPath);
        return runDownload(url, outputPath, command);
    }

    public record Download(File file, BilibiliMetadata metadata) {}

    public Download downloadBilibili(String url) throws Exception {
        if (!BilibiliMetadata.supports(url)) throw new IllegalArgumentException("请提供 B 站单视频链接");
        validatePublicHttpUrl(url);
        Path output = Path.of(System.getProperty("java.io.tmpdir"), UUID.randomUUID() + ".mp4");
        Path json = Files.createTempFile("bili-video-", ".json");
        try {
            var command = downloadCommand(url, output);
            command.addAll(1, metadataArgs(json));
            File file = runDownload(url, output, command);
            BilibiliMetadata metadata = null;
            try {
                if (Files.size(json) <= 256 * 1024)
                    metadata = BilibiliMetadata.parse(url, Files.readString(json));
            } catch (Exception e) {
                log.warn("bilibili_metadata_invalid type={}", e.getClass().getSimpleName());
            }
            return new Download(file, metadata);
        } finally {
            Files.deleteIfExists(json);
        }
    }

    private List<String> metadataArgs(Path json) {
        return List.of("--ignore-config", "--no-plugin-dirs", "--no-write-comments",
                "--encoding", "utf-8", "--no-simulate", "--print-to-file",
                "video:%(.{extractor_key,id,title,description,uploader,timestamp,_old_archive_ids})j",
                json.toString().replace("%", "%%"));
    }

    public BilibiliMetadata refreshBilibili(String videoId) throws Exception {
        String url = BilibiliMetadata.canonical(videoId);
        validatePublicHttpUrl(url);
        Path json = Files.createTempFile("bili-refresh-", ".json");
        Process process = null;
        try {
            List<String> command = new ArrayList<>(List.of(ytDlpPath, "--skip-download", "--no-playlist",
                    "--ignore-no-formats-error", "--socket-timeout", "10", "--retries", "0"));
            command.addAll(metadataArgs(json));
            appendCookieArgs(command);
            command.add(url);
            process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(json) > 256 * 1024)
                throw new IllegalStateException("B 站资料刷新失败");
            BilibiliMetadata metadata = BilibiliMetadata.parse(url, Files.readString(json));
            return metadata != null && videoId.equals(metadata.videoId()) ? metadata : null;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(json);
        }
    }

    List<String> downloadCommand(String url, Path outputPath) {
        List<String> command = new ArrayList<>();
        command.add(ytDlpPath);
        if (YouTubeLink.parse(url) != null) {
            // yt-dlp 默认仅启用 Deno，即使 Node 已在 Java 进程的 PATH 中。
            command.add("--js-runtimes");
            command.add(nodePath.isEmpty() ? "node" : "node:" + nodePath);
            command.add("--encoding");
            command.add("utf-8");
            if (!youtubeProxy.isEmpty()) {
                // 后端由 Java 启动的 yt-dlp 子进程未稳定继承 Windows 系统代理；
                // 复用 YouTube Data API 的代理配置，显式传入以走同一出口。
                command.add("--proxy");
                command.add(youtubeProxy);
            }
        }
        command.add("--no-playlist");
        command.add("--socket-timeout");
        command.add("30");
        command.add("--retries");
        command.add("10");
        // 分片重试单独设：默认继承 --retries，但分段下载（HLS/DASH）的失败模式是
        // 单分片反复断连，与整文件重试不是一回事，显式给足次数更稳。
        command.add("--fragment-retries");
        command.add("10");
        command.add("--max-filesize");
        command.add("2048M");
        // 优先选广泛兼容的 H.264/AVC + AAC 组合：仅把 AV1 文件换个 MP4 容器，
        // 在部分 macOS 与硬件组合的 Safari 上仍然放不出来。
        //
        // 分辨率与帧率分层降级：分析链路只用关键帧和音轨，4K 60帧对结果没有任何增益，
        // 却让体积涨近十倍，进而被站点限速掐断连接（实测 B 站 4K 源 386MB，传 25MB 即断）。
        // 因此依次尝试「≤1080p 且 ≤30fps → ≤1080p → 原行为」，保证源没有低规格档时仍可下载。
        command.add("-f");
        command.add("bv*[vcodec^=avc1][ext=mp4][height<=1080][fps<=30]+ba[acodec^=mp4a][ext=m4a]"
                + "/bv*[vcodec^=avc1][ext=mp4][height<=1080]+ba[acodec^=mp4a][ext=m4a]"
                + "/b[vcodec^=avc1][ext=mp4][height<=1080]"
                + "/bv*[vcodec^=avc1][ext=mp4]+ba[acodec^=mp4a][ext=m4a]"
                + "/b[vcodec^=avc1][ext=mp4]");
        command.add("--merge-output-format");
        command.add("mp4");
        command.add("--recode-video");
        command.add("mp4");
        if (ffmpegDir != null && !ffmpegDir.isBlank()) {
            command.add("--ffmpeg-location");
            command.add(ffmpegDir);
        }
        appendCookieArgs(command);
        command.add("-o");
        command.add(outputPath.toString());
        command.add(url);
        return command;
    }

    private File runDownload(String url, Path outputPath, List<String> command) throws Exception {
        Path logPath = Files.createTempFile("yt-dlp-", ".log");
        boolean keep = false;
        Process process = null;
        try {
            process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(logPath.toFile())
                    .start();
            if (!process.waitFor(30, TimeUnit.MINUTES)) {
                throw new IllegalStateException("视频链接下载超时");
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(outputPath) || Files.size(outputPath) == 0) {
                String logs = Files.readString(logPath);
                if (logs.contains("Video unavailable") || logs.contains("Private video"))
                    throw new com.example.server.task.TaskRunner.Rejected("视频不存在或不可访问");
                throw new IllegalStateException("yt-dlp 下载失败，退出码 " + process.exitValue());
            }
            log.info("url_video_downloaded host={} bytes={}", URI.create(url).getHost(), Files.size(outputPath));
            keep = true;
            return outputPath.toFile();
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                try { process.waitFor(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            // Random UUID belongs exclusively to this attempt, including .part and fragment files.
            String prefix = outputPath.getFileName().toString().replaceFirst("[.]mp4$", "");
            try (var files = Files.newDirectoryStream(outputPath.getParent(), prefix + ".*")) {
                for (Path file : files) if (!keep || !file.equals(outputPath)) deleteTemp(file);
            } catch (java.io.IOException e) { log.warn("download_fragment_cleanup_failed"); }
            deleteTemp(logPath);
        }
    }

    private void deleteTemp(Path file) {
        try { Files.deleteIfExists(file); }
        catch (java.io.IOException e) { log.warn("download_temp_cleanup_failed"); }
    }

    /**
     * 部分站点（实测 B 站）对缺少登录态的请求直接返回 HTTP 412 风控页，
     * 仅靠 User-Agent 或手工构造的 buvid3 都绕不过，必须带真实浏览器会话 cookie。
     * 两种来源互斥，显式 cookie 文件优先：服务端用它更可控，也不依赖运行时能否访问浏览器 cookie 存储
     * （macOS 上读取浏览器 cookie 需要钥匙串授权，无人值守时会失败）。
     */
    private void appendCookieArgs(List<String> command) {
        if (cookiesFile != null && !cookiesFile.isBlank()) {
            command.add("--cookies");
            command.add(cookiesFile);
            return;
        }
        if (cookiesFromBrowser != null && !cookiesFromBrowser.isBlank()) {
            command.add("--cookies-from-browser");
            command.add(cookiesFromBrowser);
        }
    }

    private void validatePublicHttpUrl(String value) throws Exception {
        URI uri = URI.create(value);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("仅支持合法的公网 HTTP/HTTPS 视频链接");
        }
        InetAddress[] resolved = InetAddress.getAllByName(host);
        if (resolved.length == 0) {
            throw new IllegalArgumentException("无法解析视频链接的主机地址");
        }
        for (InetAddress address : resolved) {
            if (isDisallowedAddress(address)) {
                throw new IllegalArgumentException("不允许访问本机、内网或保留网段地址");
            }
        }
        // 注意：这里只是应用层的尽力校验（defense-in-depth）。yt-dlp 子进程会对 host
        // 重新做一次 DNS 解析并可能跟随 302 重定向，存在 DNS rebinding / 跳转到内网的
        // TOCTOU 风险，单靠应用层字符串/首次解析校验无法彻底封堵。生产环境必须叠加网络层
        // 出口管控（egress 白名单、独立网络命名空间或出口代理），才能真正杜绝 SSRF。
    }

    /**
     * 拦截不应从服务端访问的地址：回环、任意本地、链路本地（含云元数据端点
     * 169.254.169.254）、站点内网（RFC1918）、IPv6 ULA、运营商级 NAT、组播与保留网段。
     */
    private boolean isDisallowedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()          // 0.0.0.0 / ::
                || address.isLoopbackAddress()   // 127.0.0.0/8 / ::1
                || address.isLinkLocalAddress()  // 169.254.0.0/16（含云元数据端点）/ fe80::/10
                || address.isSiteLocalAddress()  // 10/8、172.16/12、192.168/16
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xFF;
            int second = bytes[1] & 0xFF;
            if (first == 0) return true;                                     // 0.0.0.0/8 “本网络”
            if (first == 100 && second >= 64 && second <= 127) return true;  // 100.64.0.0/10 运营商级 NAT
            if (first == 169 && second == 254) return true;                  // 169.254.0.0/16 兜底
            return first >= 240;                                             // 240.0.0.0/4 保留段
        }
        if (bytes.length == 16) {
            return (bytes[0] & 0xFE) == 0xFC;                                // fc00::/7 IPv6 唯一本地地址(ULA)
        }
        return false;
    }

    /**
     * yt-dlp 的进度行用 \r 原地刷新，一个百兆视频能刷出上百行；直接截尾取错误信息会把真正的报错
     * 整个挤出窗口（实测踩过：只剩满屏 [download] 百分比，看不到失败原因）。这里先剔除进度行再截断。
     * 剔除后若什么都不剩，则退回原始日志，避免把全部上下文也一起丢掉。
     */
    private String recentLogs(String logs) {
        String cleaned = logs.lines()
                .filter(line -> !DOWNLOAD_PROGRESS.matcher(line.trim()).find())
                .collect(Collectors.joining("\n"));
        return tail(cleaned.isBlank() ? logs : cleaned, 2_000);
    }

    private String tail(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(value.length() - maxLength);
    }
}
