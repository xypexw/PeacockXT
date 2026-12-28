package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheComment(
        Long commentId,
        String content,
        String status,
        Long createBy,
        Long updateBy,
        LocalDateTime createAt,
        LocalDateTime updateAt,
        Long replyToId,
        Long postId
) {
}
