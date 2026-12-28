package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.response.MessageResponse;
import com.github.peacockxt.infrastructure.cache.MessageRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.repository.implementation.MessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.MessageProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReadMessageService {

    private final MessageRepository messageRepository;
    private final MessageRedisStore messageRedisStore;
    private final AccessGuard accessGuard;

    private static final int LIMIT_INDEX_CACHE_MISS = 300;
    private static final Pageable LIMIT_INDEX_PROVIDER = PageRequest.of(0, LIMIT_INDEX_CACHE_MISS);
    private static final int LIMIT_PAGE_SIZE = 30;
    private static final Pageable LIMIT_PAGE_PROVIDER = PageRequest.of(0, LIMIT_PAGE_SIZE);

    public List<MessageResponse> readMessages(Long channelId, Long cursorId, Long userId) {
        accessGuard.requireChannelAccess(userId, channelId, null, false);

        List<Long> messageIndex = getMessageIndex(channelId, cursorId);
        if (messageIndex.isEmpty()) {
            return Collections.emptyList();
        }
        List<CacheMessage> messages = getMessages(channelId, messageIndex);
        Map<Long, CacheMessage> replyMessages = findReplyMessage(channelId, messages);

        return responsesBuilder(messages, replyMessages);
    }

    private List<Long> getMessageIndex(Long channelId, Long cursorId) {
        Set<Long> messageIds = messageRedisStore.findMessageIdsBefore(channelId, cursorId, LIMIT_PAGE_SIZE);
        if (messageIds != null && !messageIds.isEmpty()) {
            return new ArrayList<>(messageIds);
        }

        if (cursorId == null) {
            List<Long> indexes = messageRepository.findMessageIdsByChannelIdBeforeCursor(channelId, Long.MAX_VALUE, LIMIT_INDEX_PROVIDER);
            if (indexes == null || indexes.isEmpty()) {
                return Collections.emptyList();
            }
            messageRedisStore.cacheChannelMessageIndex(channelId, indexes);
            return indexes.subList(0, Math.min(LIMIT_PAGE_SIZE, indexes.size()));
        } else {
            List<Long> indexes = messageRepository.findMessageIdsByChannelIdBeforeCursor(channelId, cursorId, LIMIT_PAGE_PROVIDER);
            return (indexes == null) ? Collections.emptyList() : indexes;
        }
    }

    private List<CacheMessage> getMessages(Long channelId, List<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheMessage> cached = messageRedisStore.findMessages(messageIds);
        Map<Long, CacheMessage> messagePool = new HashMap<>(messageIds.size());
        if (cached != null) {
            for (CacheMessage m : cached) {
                if (m != null && Objects.equals(channelId, m.channelId())) {
                    messagePool.put(m.messageId(), m);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : messageIds) {
            if (!messagePool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Message> fromDb = messageRepository.findByChannelIdAndMessageIdInOrderByMessageIdDesc(channelId, missingIds);
            List<CacheMessage> toCache = new ArrayList<>(fromDb.size());
            for (Message entity : fromDb) {
                CacheMessage cacheMessage = MessageProvider.toCacheMessage(entity);
                messagePool.put(cacheMessage.messageId(), cacheMessage);
                toCache.add(cacheMessage);
            }
            if (!toCache.isEmpty()) {
                messageRedisStore.cacheMessages(toCache);
            }
        }

        List<CacheMessage> resultList = new ArrayList<>(messageIds.size());
        for (Long id : messageIds) {
            CacheMessage msg = messagePool.get(id);
            if (msg != null) {
                resultList.add(msg);
            }
        }
        return resultList;
    }

    private Map<Long, CacheMessage> findReplyMessage(Long channelId, List<CacheMessage> messages) {
        Set<Long> replyIdsSet = new LinkedHashSet<>();
        for (CacheMessage message : messages) {
            if (message != null && message.replyToId() != null) {
                replyIdsSet.add(message.replyToId());
            }
        }

        if (replyIdsSet.isEmpty()) return Collections.emptyMap();

        List<CacheMessage> replyMessages = getMessages(channelId, new ArrayList<>(replyIdsSet));
        Map<Long, CacheMessage> replyMessageMap = new HashMap<>(replyMessages.size());
        for (CacheMessage message : replyMessages) {
            replyMessageMap.put(message.messageId(), message);
        }
        return replyMessageMap;
    }

    private List<MessageResponse> responsesBuilder(List<CacheMessage> messages, Map<Long, CacheMessage> replyMessageMap) {
        List<MessageResponse> result = new ArrayList<>();
        for (CacheMessage message : messages) {
            MessageResponse temporary = new MessageResponse();
            temporary.setMessageId(message.messageId().toString());
            temporary.setContent(message.content());
            temporary.setCreateAt(message.createAt());
            temporary.setStatus(message.status());
            if (message.senderId() != null) {
                temporary.setSenderId(message.senderId().toString());
            }

            if (message.replyToId() != null) {
                CacheMessage reply = replyMessageMap.get(message.replyToId());
                if (reply != null) {
                    temporary.setReplyToId(reply.messageId().toString());
                    temporary.setReplyContent(reply.content());
                    if (reply.senderId() != null) {
                        temporary.setReplierId(reply.senderId().toString());
                    }
                }
            }
            result.add(temporary);
        }
        return result;
    }
}
