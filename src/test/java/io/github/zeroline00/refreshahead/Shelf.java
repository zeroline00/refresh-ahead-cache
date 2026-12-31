package io.github.zeroline00.refreshahead;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.zeroline00.refreshahead.annotation.HashCacheable;
import io.github.zeroline00.refreshahead.annotation.ListCacheable;
import io.github.zeroline00.refreshahead.annotation.SetCacheable;
import io.github.zeroline00.refreshahead.annotation.ZSetCacheable;
import io.github.zeroline00.refreshahead.core.Scored;

/** Methods cached as data structures. */
public class Shelf {

    private final Storage storage;

    public Shelf(Storage storage) {
        this.storage = storage;
    }

    @Transactional
    @HashCacheable(cacheNames = "shelf", key = "#id")
    public Map<String, Item> hash(String id) {
        storage.lastLoadInTransaction = TransactionSynchronizationManager.isActualTransactionActive();
        String seen = storage.load(id);
        return Map.of("main", new Item(seen, 10));
    }

    @ListCacheable(cacheNames = "shelf")
    public List<Item> list(String id) {
        return List.of(new Item(storage.load(id), 1), new Item("second", 2));
    }

    @SetCacheable(cacheNames = "shelf", key = "'set:' + #id")
    public Set<String> set(String id) {
        return Set.of(storage.load(id));
    }

    @ZSetCacheable(cacheNames = "shelf", key = "'zset:' + #p0")
    public List<Scored<String>> ranking(String id) {
        return List.of(new Scored<>("high", 9), new Scored<>(storage.load(id), 1));
    }

    @CacheEvict(cacheNames = "shelf", key = "#id")
    public void evict(String id) {
    }
}
