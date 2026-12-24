package com.tomato.live.dispatch;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.time.DbClock;
import com.tomato.live.riders.RiderLocationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
public class DispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(DispatchScheduler.class);
    private static final int BATCH_SIZE = 10;

    private final DispatchService dispatchService;
    private final RiderLocationStore locationStore;
    private final DbClock dbClock;
    private final long offlineAfterSeconds;

    public DispatchScheduler(
            DispatchService dispatchService,
            RiderLocationStore locationStore,
            DbClock dbClock,
            AppProperties properties
    ) {
        this.dispatchService = dispatchService;
        this.locationStore = locationStore;
        this.dbClock = dbClock;
        this.offlineAfterSeconds = Math.max(10L, properties.dispatch().offlineAfterSeconds());
    }

    @Scheduled(fixedDelayString = "${app.dispatch.sweep-interval-ms:5000}")
    public void runDispatchSweep() {
        try {
            int expired = dispatchService.expireStaleOffers();
            int offered = dispatchService.processDueJobs(BATCH_SIZE);
            if (expired > 0 || offered > 0) {
                log.info("Dispatch sweep complete: expiredOffers={}, createdOffers={}", expired, offered);
            }
        } catch (Exception ex) {
            log.warn("Dispatch sweep failed: {}", ex.getMessage());
        }
    }

    /**
     * 60-second offline sweeper: removes stale riders from Redis riders:geo,
     * marks them OFFLINE in PostgreSQL, and expires their pending OFFERED offers.
     */
    @Scheduled(fixedDelay = 60000L)
    public void runOfflineRiderSweep() {
        try {
            long cutoffEpoch = dbClock.now().toEpochSecond() - offlineAfterSeconds;
            List<UUID> staleRiders = locationStore.evictStaleRiders(cutoffEpoch);
            if (!staleRiders.isEmpty()) {
                int markedOffline = dispatchService.markRidersOfflineAndExpireOffers(staleRiders);
                log.info("Offline sweeper evicted {} stale riders (markedOffline={})", staleRiders.size(), markedOffline);
            }
        } catch (Exception ex) {
            log.warn("Offline rider sweeper failed: {}", ex.getMessage());
        }
    }
}
