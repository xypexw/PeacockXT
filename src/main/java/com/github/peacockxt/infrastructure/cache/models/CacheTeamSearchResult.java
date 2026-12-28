package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.util.List;

@Builder
public record CacheTeamSearchResult(List<Long> teamIds) {
}
