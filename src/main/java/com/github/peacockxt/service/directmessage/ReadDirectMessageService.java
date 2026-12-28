package com.github.peacockxt.service.directmessage;

import com.github.peacockxt.dto.response.DirectMessageResponse;
import com.github.peacockxt.infrastructure.cache.DirectMessageRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.DirectMessageProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ReadDirectMessageService {

    private static final int CACHE_LIMIT = 300;
    private static final int DEFAULT_LIMIT = 50;
    private static final Pageable PAGEABLE = PageRequest.of(0, DEFAULT_LIMIT);

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisStore directMessageRedisStore;
    private final AccessGuard accessGuard;

    public List<DirectMessageResponse> readDirectMessage(Long sessionId, Long cursor, Long userId) {
        accessGuard.requireSessionParticipant(userId, sessionId);

        List<Long> indexes = getDirectMessageIndex(sessionId, cursor);
        if (indexes.isEmpty()) {
            return Collections.emptyList();
        }
        List<CacheDirectMessage> directMessages = getDirectMessages(indexes);
        Map<Long, CacheDirectMessage> replyMap = replyMessageMapBuilder(directMessages);
        return directMessageResponseListBuilder(sessionId, directMessages, replyMap);
    }

    private List<Long> getDirectMessageIndex(Long sessionId, Long cursorId) {
        Set<Long> messageIds = directMessageRedisStore.findDirectMessageIdsBefore(sessionId, cursorId, DEFAULT_LIMIT);
        if (messageIds == null || messageIds.isEmpty()) {
            if (cursorId == null) {
                Pageable pageableForCacheMiss = PageRequest.of(0, CACHE_LIMIT);
                List<Long> indexes = directMessageRepository.findMessageIdsBySessionIdBeforeCursor(
                        sessionId, Long.MAX_VALUE, pageableForCacheMiss
                );
                if (indexes == null || indexes.isEmpty()) {
                    return Collections.emptyList();
                }
                directMessageRedisStore.cacheSessionMessageIndex(sessionId, indexes);
                return indexes.subList(0, Math.min(DEFAULT_LIMIT, indexes.size()));
            } else {
                List<Long> indexes = directMessageRepository.findMessageIdsBySessionIdBeforeCursor(
                        sessionId, cursorId, PAGEABLE
                );
                return (indexes == null) ? Collections.emptyList() : indexes;
            }
        }
        return new ArrayList<>(messageIds);
    }

    private List<CacheDirectMessage> getDirectMessages(List<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheDirectMessage> cached = directMessageRedisStore.findDirectMessages(messageIds);
        Map<Long, CacheDirectMessage> dmPool = new HashMap<>(messageIds.size());
        if (cached != null) {
            for (CacheDirectMessage dm : cached) {
                if (dm != null) {
                    dmPool.put(dm.messageId(), dm);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : messageIds) {
            if (!dmPool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<DirectMessage> fromDb = directMessageRepository.findAllById(missingIds);
            List<CacheDirectMessage> toCache = new ArrayList<>(fromDb.size());
            for (DirectMessage entity : fromDb) {
                CacheDirectMessage cacheDm = DirectMessageProvider.toCacheDirectMessage(entity);
                dmPool.put(cacheDm.messageId(), cacheDm);
                toCache.add(cacheDm);
            }
            if (!toCache.isEmpty()) {
                directMessageRedisStore.cacheDirectMessages(toCache);
            }
        }

        List<CacheDirectMessage> result = new ArrayList<>(messageIds.size());
        for (Long id : messageIds) {
            CacheDirectMessage dm = dmPool.get(id);
            if (dm != null) {
                result.add(dm);
            }
        }
        return result;
    }

    Map<Long, CacheDirectMessage> replyMessageMapBuilder(List<CacheDirectMessage> directMessageList) {
        Set<Long> replyIdSet = new LinkedHashSet<>();
        for (CacheDirectMessage directMessage : directMessageList) {
            if (directMessage != null && directMessage.replyToId() != null) {
                replyIdSet.add(directMessage.replyToId());
            }
        }
        if (replyIdSet.isEmpty()) {
            return Collections.emptyMap();
        }
        List<CacheDirectMessage> replyMessages = getDirectMessages(new ArrayList<>(replyIdSet));
        Map<Long, CacheDirectMessage> result = new HashMap<>(replyMessages.size());
        for (CacheDirectMessage directMessage : replyMessages) {
            result.put(directMessage.messageId(), directMessage);
        }
        return result;
    }

    List<DirectMessageResponse> directMessageResponseListBuilder(Long sessionId,
                                                                 List<CacheDirectMessage> directMessages,
                                                                 Map<Long, CacheDirectMessage> replyMessages) {
        List<DirectMessageResponse> result = new ArrayList<>();
        for (CacheDirectMessage directMessage : directMessages) {
            if (directMessage == null) continue;

            DirectMessageResponse directMessageResponse = new DirectMessageResponse();
            directMessageResponse.setMessageId(directMessage.messageId().toString());
            if (directMessage.senderId() != null) {
                directMessageResponse.setSenderId(directMessage.senderId().toString());
            }
            directMessageResponse.setStatus(directMessage.status());
            directMessageResponse.setContent(directMessage.content());
            directMessageResponse.setCreateAt(directMessage.createAt());

            if (directMessage.replyToId() != null && replyMessages.containsKey(directMessage.replyToId())) {
                CacheDirectMessage replyMessage = replyMessages.get(directMessage.replyToId());
                if (sessionId.equals(replyMessage.sessionId())) {
                    directMessageResponse.setReplyToId(directMessage.replyToId().toString());
                    directMessageResponse.setReplyContent(replyMessage.content());
                    if (replyMessage.senderId() != null) {
                        directMessageResponse.setReplierId(replyMessage.senderId().toString());
                    }
                }
            }
            result.add(directMessageResponse);
        }
        return result;
    }
}
