package com.github.peacockxt.dto.request.createrequest;
public record CreateDirectMessageRequest(
        String content,
        Long replyToId
) {}