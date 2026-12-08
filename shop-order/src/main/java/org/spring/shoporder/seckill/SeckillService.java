package org.spring.shoporder.seckill;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.spring.shopcommon.checkout.ProductQuote;
import org.spring.shopcommon.checkout.PurchaseItems;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.logging.BizLog;
import org.spring.shopcommon.trace.TraceContext;
import org.spring.shopmessaging.JdbcMessageInbox;
import org.spring.shopmessaging.JdbcMessageOutbox;
import org.spring.shopmessaging.MessageEvent;
import org.spring.shopmessaging.trade.TradeEvents;
import org.spring.shoporder.checkout.CheckoutQuoteService;
import org.spring.shoporder.order.OrderService;
import org.spring.shoporder.order.OrderStore;
import org.spring.shoporder.order.SeckillOrderCompensator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Service
@ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.seckill.enabled"}, havingValue = "true")
public class SeckillService implements SeckillOrderCompensator {
    private static final Logger log = LoggerFactory.getLogger(SeckillService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final SeckillStore store;
    private final SeckillRedisStock redisStock;
    private final OrderStore orderStore;
    private final OrderService orderService;
    private final CheckoutQuoteService checkout;
    private final JdbcMessageOutbox outbox;
    private final JdbcMessageInbox inbox;
    private final TradeEvents events;
    private final ObjectMapper json;
    private final TransactionTemplate writes;

    SeckillService(SeckillStore store, SeckillRedisStock redisStock, OrderStore orderStore,
                   OrderService orderService, CheckoutQuoteService checkout,
                   JdbcMessageOutbox outbox, DataSource source, TradeEvents events,
                   ObjectMapper json, PlatformTransactionManager manager) {
        this.store = store;
        this.redisStock = redisStock;
        this.orderStore = orderStore;
        this.orderService = orderService;
        this.checkout = checkout;
        this.outbox = outbox;
        this.inbox = new JdbcMessageInbox(source);
        this.events = events;
        this.json = json;
        this.writes = new TransactionTemplate(manager);
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @BizLog(action = "SECKILL_CAMPAIGN_CREATE", bizId = "#result.campaignId")
    public CampaignView createCampaign(CreateCampaignCommand cmd) {
        if (cmd == null || cmd.skuId() == null || !cmd.skuId().matches("[1-9][0-9]{0,18}")
                || cmd.seckillPriceFen() < 0 || cmd.seckillPriceFen() > 1_000_000_000
                || cmd.totalQuota() < 1 || cmd.totalQuota() > 1_000_000
                || cmd.maxPerUser() < 1 || cmd.maxPerUser() > 100
                || cmd.startsAt() == null || cmd.endsAt() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        Instant now = Instant.now();
        if (!cmd.endsAt().isAfter(cmd.startsAt()) || !cmd.endsAt().isAfter(now)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        String campaignId = (cmd.campaignId() == null || cmd.campaignId().isBlank())
                ? UUID.randomUUID().toString()
                : cmd.campaignId();
        if (!TradeEvents.validOrderNo(campaignId)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        long skuId = Long.parseLong(cmd.skuId());
        Duration ttl = Duration.between(now, cmd.endsAt()).plusDays(7);
        database(() -> writes.execute(status -> {
            store.insertCampaign(campaignId, skuId, cmd.seckillPriceFen(), cmd.totalQuota(), cmd.maxPerUser(),
                    cmd.startsAt(), cmd.endsAt());
            redisStock.warmup(campaignId, skuId, cmd.totalQuota(), ttl);
            return null;
        }));
        var saved = store.findCampaign(campaignId);
        return toView(saved);
    }

    @BizLog(action = "SECKILL_ORDER_SUBMIT", bizId = "#result.data.requestId")
    public SubmitResult submit(long userId, String idempotencyKey, String campaignId, long addressId, int quantity) {
        if (!TradeEvents.validOrderNo(campaignId) || addressId <= 0 || quantity < 1 || quantity > 100) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        String hash = InternalJwtProtocol.digest(campaignId + ":" + addressId + ":" + quantity);
        var existing = database(() -> store.findByIdempotency(userId, idempotencyKey));
        if (existing != null) {
            if (!hash.equals(existing.requestHash())) throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
            return new SubmitResult(toView(existing), false);
        }

        var campaign = database(() -> store.findCampaign(campaignId));
        if (campaign == null) throw new BusinessException(ErrorCode.NOT_FOUND);
        Instant now = Instant.now();
        if (!"ACTIVE".equals(campaign.status()) || now.isBefore(campaign.startsAt()) || !now.isBefore(campaign.endsAt())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT);
        }
        if (quantity > campaign.maxPerUser()) {
            throw new BusinessException(ErrorCode.SECKILL_LIMIT_EXCEEDED);
        }

        var deducted = redisStock.deduct(campaignId, campaign.skuId(), quantity, userId, campaign.maxPerUser());
        switch (deducted) {
            case SOLD_OUT -> throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH);
            case LIMIT_EXCEEDED -> throw new BusinessException(ErrorCode.SECKILL_LIMIT_EXCEEDED);
            case NOT_READY -> throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            case OK -> { }
        }

        String requestId = UUID.randomUUID().toString();
        String orderNo = UUID.randomUUID().toString();
        String trace = MDC.get(TraceContext.MDC_KEY);
        if (trace == null) trace = TraceContext.newId();
        final String effectiveTrace = trace;
        try {
            database(() -> writes.execute(status -> {
                store.insertRequest(requestId, campaignId, userId, campaign.skuId(), quantity, addressId,
                        idempotencyKey, hash, orderNo);
                var payload = new TradeEvents.SeckillOrderRequested(
                        requestId, campaignId, orderNo, Long.toString(userId), addressId,
                        Long.toString(campaign.skuId()), quantity, campaign.seckillPriceFen(), hash);
                outbox.enqueue(TradeEvents.SECKILL_ORDER,
                        events.encode(TradeEvents.SECKILL_ORDER, orderNo, effectiveTrace, payload));
                return null;
            }));
        } catch (DuplicateKeyException duplicate) {
            redisStock.release(campaignId, campaign.skuId(), quantity, userId, orderNo);
            var replay = database(() -> store.findByIdempotency(userId, idempotencyKey));
            if (replay != null) {
                if (!hash.equals(replay.requestHash())) throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
                return new SubmitResult(toView(replay), false);
            }
            throw duplicate;
        } catch (RuntimeException failure) {
            redisStock.release(campaignId, campaign.skuId(), quantity, userId, orderNo);
            throw failure;
        }

        var saved = database(() -> store.findByRequestId(userId, requestId));
        return new SubmitResult(toView(saved), true);
    }

    public RequestView findRequest(long userId, String requestId) {
        if (!TradeEvents.validOrderNo(requestId)) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var found = database(() -> store.findByRequestId(userId, requestId));
        if (found == null) throw new BusinessException(ErrorCode.NOT_FOUND);
        return toView(found);
    }

    public CampaignView findCampaign(String campaignId) {
        if (!TradeEvents.validOrderNo(campaignId)) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var found = database(() -> store.findCampaign(campaignId));
        if (found == null) throw new BusinessException(ErrorCode.NOT_FOUND);
        return toView(found);
    }

    public void receive(String tag, MessageEvent message) {
        var event = events.decode(tag, message);
        String trace = event.traceId() == null ? TraceContext.newId() : event.traceId();
        try (var scope = TraceContext.open(trace)) {
            boolean first = inbox.consumeOnce(TradeEvents.SECKILL_ORDER_GROUP, event.eventId(), () -> {
                if (!TradeEvents.SECKILL_ORDER.equals(event.eventType())) {
                    throw new IllegalArgumentException("Unexpected seckill tag");
                }
                var payload = events.payload(event, TradeEvents.SeckillOrderRequested.class);
                processSeckillOrder(payload, trace);
            });
            log.info("event=SECKILL_ORDER_CONSUMED orderNo={} eventId={} firstDelivery={}",
                    event.aggregateId(), event.eventId(), first);
        }
    }

    void processSeckillOrder(TradeEvents.SeckillOrderRequested cmd, String trace) {
        var req = store.findByOrderNo(cmd.orderNo());
        if (req == null) throw new IllegalArgumentException("Unknown seckill request");
        if (!"ACCEPTED".equals(req.status())) return;

        long userId = Long.parseLong(cmd.userId());
        final CheckoutQuoteService.ResolvedOrderBasis basis;
        try {
            basis = checkout.resolveOrderBasis(userId, cmd.addressId(),
                    List.of(new PurchaseItems.Item(cmd.skuId(), cmd.quantity())));
        } catch (BusinessException failure) {
            if (ErrorCode.DEPENDENCY_UNAVAILABLE.name().equals(failure.getBusinessCode())
                    || ErrorCode.CIRCUIT_OPEN.name().equals(failure.getBusinessCode())) {
                throw failure;
            }
            failRequestAndScheduleCompensate(cmd.orderNo(), failure.getBusinessCode());
            return;
        }

        var origin = basis.items().get(0).product();
        var seckillProduct = new ProductQuote.Line(
                origin.skuId(), origin.productId(), origin.productName(), origin.specName(),
                origin.weightGram(), cmd.seckillPriceFen(), origin.productVersion(), origin.skuVersion());
        var quotedItems = List.of(new OrderStore.QuotedItem(seckillProduct, cmd.quantity()));
        long weightGram = origin.weightGram() * cmd.quantity();
        long goodsFen = cmd.seckillPriceFen() * cmd.quantity();
        long freightFen = 1000 + ((Math.max(0, weightGram - 20_000) + 9_999) / 10_000) * 500;
        long payableFen = goodsFen + freightFen;
        String itemSnapshotJson = writeJson(quotedItems);
        var tradeItems = List.of(new TradeEvents.Item(cmd.skuId(), cmd.quantity()));

        boolean created = Boolean.TRUE.equals(writes.execute(status -> {
            orderStore.lockQuota(userId);
            var latest = store.findByOrderNo(cmd.orderNo());
            if (latest == null || !"ACCEPTED".equals(latest.status())) return false;
            if (!orderStore.takeQuota(userId)) {
                store.markTerminalByOrderNo(cmd.orderNo(), "FAILED", ErrorCode.ORDER_LIMIT_EXCEEDED.name());
                registerCompensationAfterCommit(cmd.orderNo());
                return false;
            }
            orderStore.createSeckill(cmd.orderNo(), userId, "seckill:" + cmd.requestId(), cmd.requestHash(),
                    cmd.campaignId(), basis.addressSnapshotJson(), itemSnapshotJson,
                    goodsFen, freightFen, payableFen, weightGram);
            store.markOrderCreated(cmd.requestId());
            if (!orderService.syncReserveEnabled()) {
                var reserve = new TradeEvents.Reserve(cmd.orderNo(), TradeEvents.WAREHOUSE, tradeItems,
                        TradeEvents.requestHash(TradeEvents.WAREHOUSE, tradeItems));
                outbox.enqueue(TradeEvents.RESERVE, events.encode(TradeEvents.RESERVE, cmd.orderNo(), trace, reserve));
            }
            return true;
        }));

        if (created && orderService.syncReserveEnabled()) {
            orderService.reserveSeckillSynchronously(userId, cmd.orderNo(), quotedItems, tradeItems, trace);
        }
    }

    private void failRequestAndScheduleCompensate(String orderNo, String failureCode) {
        writes.executeWithoutResult(status -> {
            store.markTerminalByOrderNo(orderNo, "FAILED", failureCode);
            registerCompensationAfterCommit(orderNo);
        });
    }

    private void registerCompensationAfterCommit(String orderNo) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    compensateAfterCommit(orderNo);
                }
            });
        }
    }

    @Override
    public void markOrderTerminalInTx(String orderNo, String status, String failureCode) {
        store.markTerminalByOrderNo(orderNo, status, failureCode);
    }

    @Override
    public void compensateAfterCommit(String orderNo) {
        var req = store.findByOrderNo(orderNo);
        if (req == null || req.redisCompensated()) return;
        if (!"FAILED".equals(req.status()) && !"CLOSED".equals(req.status())) return;
        if (redisStock.release(req.campaignId(), req.skuId(), req.quantity(), req.userId(), req.orderNo())) {
            store.markCompensated(req.requestId());
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void compensatePending() {
        for (var req : store.dueCompensations(16)) {
            if (redisStock.release(req.campaignId(), req.skuId(), req.quantity(), req.userId(), req.orderNo())) {
                store.markCompensated(req.requestId());
            }
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Failed to serialize seckill items", failure);
        }
    }

    private static <T> T database(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (TransientDataAccessException | DataAccessResourceFailureException | RecoverableDataAccessException
                 | CannotCreateTransactionException unavailable) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, unavailable);
        }
    }

    private static CampaignView toView(SeckillStore.Campaign c) {
        return new CampaignView(
                c.campaignId(), Long.toString(c.skuId()), c.seckillPriceFen(), c.totalQuota(), c.maxPerUser(),
                OffsetDateTime.ofInstant(c.startsAt(), ZONE), OffsetDateTime.ofInstant(c.endsAt(), ZONE), c.status());
    }

    private static RequestView toView(SeckillStore.Request r) {
        return new RequestView(
                r.requestId(), r.campaignId(), r.orderNo(), Long.toString(r.skuId()),
                r.quantity(), r.status(), r.failureCode(), r.createdAt());
    }

    public record CreateCampaignCommand(String campaignId, String skuId, long seckillPriceFen, int totalQuota,
                                        int maxPerUser, Instant startsAt, Instant endsAt) { }

    public record CampaignView(String campaignId, String skuId, long seckillPriceFen, int totalQuota,
                               int maxPerUser, OffsetDateTime startsAt, OffsetDateTime endsAt, String status) { }

    public record RequestView(String requestId, String campaignId, String orderNo, String skuId,
                              int quantity, String status, String failureCode, OffsetDateTime createdAt) { }

    public record SubmitResult(RequestView data, boolean created) { }
}
