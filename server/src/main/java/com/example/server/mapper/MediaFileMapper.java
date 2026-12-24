package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.MediaFile;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MediaFileMapper extends BaseMapper<MediaFile> {

    @org.apache.ibatis.annotations.Select("""
            SELECT m.id FROM media_files m JOIN agent_checkpoints c ON c.media_id=m.id
            WHERE m.user_id=#{user} AND m.content_hash=#{hash} AND m.id<>#{except}
              AND m.status='COMPLETED' AND c.checkpoint_key='media:context'
            ORDER BY c.updated_at DESC LIMIT 1
            """)
    Long findContextOwner(@org.apache.ibatis.annotations.Param("user") Long user,
                          @org.apache.ibatis.annotations.Param("hash") String hash,
                          @org.apache.ibatis.annotations.Param("except") Long except);
}
