package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class ChannelProvider {

    private final ChannelRepository channelRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;

    public Optional<CacheChannel> findById(Long channelId) {
        if (channelId == null) {
            return Optional.empty();
        }
        CacheChannel cached = teamChannelRedisDao.getChannelInfo(channelId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Channel channel = channelRepository.getChannelByChannelId(channelId);
        if (channel == null) {
            return Optional.empty();
        }

        CacheChannel cacheChannel = toCacheChannel(channel);
        teamChannelRedisDao.saveChannelInfo(cacheChannel.getChannelId(), cacheChannel);
        return Optional.of(cacheChannel);
    }

    public static CacheChannel toCacheChannel(Channel channel) {
        if (channel == null) {
            return null;
        }
        return CacheChannel.builder()
                .channelId(channel.getChannelId())
                .name(channel.getName())
                .description(channel.getDescription())
                .status(channel.getStatus())
                .createBy(channel.getCreateBy())
                .updateBy(channel.getUpdateBy())
                .createAt(channel.getCreateAt())
                .updateAt(channel.getUpdateAt())
                .teamId(channel.getTeamId())
                .build();
    }
}
