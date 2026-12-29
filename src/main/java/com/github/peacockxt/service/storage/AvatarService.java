package com.github.peacockxt.service.storage;

import com.github.peacockxt.infrastructure.cache.UserSessionRedisStore;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.models.User;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.service.RedisRetryManager;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@AllArgsConstructor
@Slf4j
public class AvatarService {

    private static final String AVATAR_KEY_PREFIX = "avatars/";

    private final UserRepository userRepository;
    private final UserSessionRedisStore userSessionRedisStore;
    private final RedisRetryManager redisRetryManager;
    private final PublicStorageUploader publicStorageUploader;

    @Transactional
    public void updateAvatarLink(String objectName, Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> AppException.notFound("User does not exist"));
        String oldAvatarUrl = user.getAvatarUrl();
        user.setAvatarUrl(objectName);
        userRepository.save(user);

        executeAfterCommit(() -> {
            userSessionRedisStore.evictUserProfile(userId);
            deleteOldAvatarObject(oldAvatarUrl, objectName);
        });
    }

    @Transactional
    public void deleteAvatarLink(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> AppException.notFound("User does not exist"));
        String oldAvatarUrl = user.getAvatarUrl();
        user.setAvatarUrl("");
        userRepository.save(user);

        executeAfterCommit(() -> {
            userSessionRedisStore.evictUserProfile(userId);
            deleteOldAvatarObject(oldAvatarUrl, null);
        });
    }

    private void deleteOldAvatarObject(String oldAvatarUrl, String newAvatarUrl) {
        if (oldAvatarUrl != null
                && !oldAvatarUrl.isBlank()
                && !oldAvatarUrl.equals(newAvatarUrl)
                && oldAvatarUrl.startsWith(AVATAR_KEY_PREFIX)) {
            publicStorageUploader.deleteObject(oldAvatarUrl);
        }
    }

    private void executeAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        LoggingStandard.STORAGE_POST_COMMIT_FAILED
                                .apply(log.atError(), Outcome.FAILURE)
                                .addKeyValue(Field.LABEL_UPLOAD_TYPE, "USER_AVATAR")
                                .setCause(e)
                                .log("Failed to execute avatar task after transaction commit");
                        redisRetryManager.execute(task);
                    }
                }
            });
        } else {
            redisRetryManager.execute(task);
        }
    }
}
