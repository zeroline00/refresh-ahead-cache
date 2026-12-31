package io.github.zeroline00.refreshahead;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The application under test. */
public class Catalog {

    private final Storage storage;

    public Catalog(Storage storage) {
        this.storage = storage;
    }

    @Cacheable(cacheNames = "products", sync = true)
    public String product(String id) {
        return storage.load(id);
    }

    @Cacheable(cacheNames = "products")
    public String productNoSync(String id) {
        return storage.load(id);
    }

    @Cacheable(cacheNames = "plain", sync = true)
    public String plain(String id) {
        return storage.load(id);
    }

    @Transactional
    @Cacheable(cacheNames = "products", sync = true)
    public String transactional(String id) {
        storage.lastLoadInTransaction = TransactionSynchronizationManager.isActualTransactionActive();
        return storage.load(id);
    }

    @Audited
    @Cacheable(cacheNames = "products", sync = true)
    public String audited(String id) {
        return storage.load(id);
    }

    @Cacheable(cacheNames = "products", sync = true)
    public String nothing(String id) {
        storage.load(id);
        return id.startsWith("null") ? null : storage.version;
    }

    @CacheEvict(cacheNames = "products")
    public void evict(String id) {
    }

    @CacheEvict(cacheNames = "products", allEntries = true)
    public void evictAll() {
    }

    @CachePut(cacheNames = "products", key = "#id")
    public String update(String id, String value) {
        return value;
    }
}
