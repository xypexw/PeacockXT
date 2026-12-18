package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.repository.implementation.PostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PostProvider {

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;

    public Optional<CachePost> findById(Long postId) {
        if (postId == null) {
            return Optional.empty();
        }
        CachePost cached = postRedisDao.getPostData(postId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Post post = postRepository.findById(postId).orElse(null);
        if (post == null) {
            return Optional.empty();
        }

        CachePost cachePost = toCachePost(post);
        postRedisDao.savePostBatch(Collections.singletonList(cachePost));
        return Optional.of(cachePost);
    }

    public static CachePost toCachePost(Post post) {
        if (post == null) {
            return null;
        }
        return CachePost.builder()
                .postId(post.getPostId())
                .title(post.getTitle())
                .description(post.getDescription())
                .status(post.getStatus())
                .createAt(post.getCreateAt())
                .updateAt(post.getUpdateAt())
                .createBy(post.getCreateBy())
                .updateBy(post.getUpdateBy())
                .teamId(post.getTeamId())
                .build();
    }
}
