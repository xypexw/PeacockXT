package com.github.peacockxt.dto.request.createrequest;
public record CreateCommentRequest(
        String content,
        Long replyToId
) {}