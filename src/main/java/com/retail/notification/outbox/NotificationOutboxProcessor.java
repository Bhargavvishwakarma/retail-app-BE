package com.retail.notification.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.retail.platform.PlatformAccessService;
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import com.retail.tenancy.TenantMigrationReadiness;

import java.util.List;
import java.util.UUID;

/** Polls committed outbox rows asynchronously from product and sale request threads. */
@Component
@Slf4j
public class NotificationOutboxProcessor {

    private final NotificationOutboxWorker worker;
    private final PlatformAccessService platformAccess;
    private final TenantMigrationReadiness migrationReadiness;

    public NotificationOutboxProcessor(NotificationOutboxWorker worker) {
        this(worker, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public NotificationOutboxProcessor(NotificationOutboxWorker worker,
                                       PlatformAccessService platformAccess,
                                       TenantMigrationReadiness migrationReadiness) {
        this.worker = worker;
        this.platformAccess = platformAccess;
        this.migrationReadiness = migrationReadiness;
    }

    @Scheduled(fixedDelayString = "${app.notifications.outbox.poll-interval-ms:1000}")
    public void processPendingEvents() {
        if (migrationReadiness != null && !migrationReadiness.isReady()) {
            return;
        }
        if (platformAccess == null) {
            processInCurrentContext();
            return;
        }
        UUID backgroundUserId = UUID.fromString("00000000-0000-0000-0000-000000000000");
        for (PlatformAccessService.TenantRecord tenant : platformAccess.findActiveTenants()) {
            TenantContext.set(new TenantInfo(
                    tenant.id(), tenant.storeId(), tenant.schemaName(), backgroundUserId,
                    "OWNER", 0, 0));
            try {
                processInCurrentContext();
            } finally {
                TenantContext.clear();
            }
        }
    }

    private void processInCurrentContext() {
        final List<UUID> eventIds;
        try {
            eventIds = worker.claimReadyEvents();
        } catch (RuntimeException exception) {
            log.error("notification_outbox_claim_failed errorType={}", exception.getClass().getSimpleName(), exception);
            return;
        }

        for (UUID eventId : eventIds) {
            try {
                worker.processClaimedEvent(eventId);
            } catch (RuntimeException exception) {
                log.error("notification_outbox_processing_failed eventId={} errorType={}",
                        eventId, exception.getClass().getSimpleName(), exception);
                try {
                    worker.recordFailure(eventId, exception);
                } catch (RuntimeException recoveryException) {
                    log.error("notification_outbox_failure_recording_failed eventId={} errorType={}",
                            eventId, recoveryException.getClass().getSimpleName(), recoveryException);
                }
            }
        }
    }
}
