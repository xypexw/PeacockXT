package com.github.peacockxt.dto.request.createrequest;
import java.time.LocalDateTime;

public record CreateEventRequest(
        String title,
        String content,
        LocalDateTime startTime,
        LocalDateTime endTime
) {}