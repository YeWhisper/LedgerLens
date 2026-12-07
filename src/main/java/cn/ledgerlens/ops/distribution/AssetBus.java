package cn.ledgerlens.ops.distribution;

import cn.ledgerlens.ops.asset.AssetRegistry;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 通过 Redis 转发资产变更通知，使其他服务实例及时失效本地缓存。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
@ConditionalOnProperty(name = "ledger.ops.redis-enabled", havingValue = "true")
class AssetBus {
    private static final Logger LOG = LoggerFactory.getLogger(AssetBus.class);
    private static final String TOPIC = "ledgerlens.asset.v1";
    private final RedisConnectionFactory factory;
    private final StringRedisTemplate redis;
    private final AssetRegistry assets;
    private final ObjectMapper json;
    /**
     * Redis 消息监听容器
     */
    private RedisMessageListenerContainer listener;

    AssetBus(RedisConnectionFactory factory, StringRedisTemplate redis, AssetRegistry assets, ObjectMapper json) {
        this.factory = factory;
        this.redis = redis;
        this.assets = assets;
        this.json = json;
    }

    @Scheduled(fixedDelay = 5000)
    synchronized void connect() {
        if (listener != null)
            return;
        var container = new RedisMessageListenerContainer();
        try {
            container.setConnectionFactory(factory);
            container.addMessageListener((message, pattern) -> {
                try {
                    var change = json.readValue(message.getBody(), AssetRegistry.Changed.class);
                    assets.invalidate(change);
                } catch (Exception ex) {
                    LOG.warn("Ignored invalid asset notification");
                }
            }, new ChannelTopic(TOPIC));
            container.afterPropertiesSet();
            container.start();
            listener = container;
        } catch (Exception ex) {
            try {
                container.destroy();
            } catch (Exception ignored) {
            }
            LOG.warn("Asset notifications unavailable; database refresh is active");
        }
    }

    @EventListener
    void notifyPeers(AssetRegistry.Changed event) {
        try {
            redis.convertAndSend(TOPIC, json.writeValueAsString(event));
        } catch (Exception e) {
            LOG.warn("Asset notification deferred to database refresh");
        }
    }

    @PreDestroy
    synchronized void stop() throws Exception {
        if (listener != null)
            listener.destroy();
    }
}
