package org.spring.shoporder.seckill;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.servlet.http.HttpServletRequest;
import org.spring.shopcommon.checkout.PurchaseItems;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalIdentity;
import org.spring.shopcommon.result.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.Collections;

@RestController
@ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.seckill.enabled"}, havingValue = "true")
public class SeckillController {
    private final SeckillService seckill;

    public SeckillController(SeckillService seckill) {
        this.seckill = seckill;
    }

    @PostMapping(path = "/api/v1/admin/seckill/campaigns", consumes = "application/json")
    public ResponseEntity<Result<SeckillService.CampaignView>> createCampaign(
            HttpServletRequest request,
            @RequestBody CreateCampaignInput input) {
        owner(request);
        if (input == null || input.startsAt() == null || input.endsAt() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        var view = seckill.createCampaign(new SeckillService.CreateCampaignCommand(
                input.campaignId(), input.skuId(), input.seckillPriceFen(), input.totalQuota(),
                input.maxPerUser(), input.startsAt().toInstant(), input.endsAt().toInstant()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .location(URI.create("/api/v1/seckill/campaigns/" + view.campaignId()))
                .body(Result.success(view));
    }

    @PostMapping(path = "/api/v1/seckill/orders", consumes = "application/json")
    public ResponseEntity<Result<SeckillService.RequestView>> submit(
            HttpServletRequest request,
            @RequestBody SubmitInput input) {
        long userId = owner(request);
        String key = idempotencyKey(request);
        if (input == null || input.addressId() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        long addressId = PurchaseItems.positiveId(input.addressId());
        var result = seckill.submit(userId, key, input.campaignId(), addressId, input.quantity());
        HttpStatus status = result.created() ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .location(URI.create("/api/v1/seckill/orders/" + result.data().requestId()))
                .body(Result.success(result.data()));
    }

    @GetMapping("/api/v1/seckill/campaigns/{campaignId}")
    public ResponseEntity<Result<SeckillService.CampaignView>> campaignDetail(
            HttpServletRequest request,
            @PathVariable("campaignId") String campaignId) {
        owner(request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Result.success(seckill.findCampaign(campaignId)));
    }

    @GetMapping("/api/v1/seckill/orders/{requestId}")
    public ResponseEntity<Result<SeckillService.RequestView>> detail(
            HttpServletRequest request,
            @PathVariable("requestId") String requestId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Result.success(seckill.findRequest(owner(request), requestId)));
    }

    private static long owner(HttpServletRequest request) {
        if (!(request.getAttribute(InternalIdentity.ATTRIBUTE) instanceof InternalIdentity identity)
                || !"user".equals(identity.kind()) || identity.userId() == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        return Long.parseLong(identity.userId());
    }

    private static String idempotencyKey(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() != 1 || !keys.get(0).matches("[A-Za-z0-9._:-]{16,128}")) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        return keys.get(0);
    }

    public record CreateCampaignInput(
            @JsonDeserialize(using = PurchaseItems.StringId.class) String campaignId,
            @JsonDeserialize(using = PurchaseItems.StringId.class) String skuId,
            long seckillPriceFen,
            int totalQuota,
            int maxPerUser,
            OffsetDateTime startsAt,
            OffsetDateTime endsAt) { }

    public record SubmitInput(
            @JsonDeserialize(using = PurchaseItems.StringId.class) String campaignId,
            @JsonDeserialize(using = PurchaseItems.StringId.class) String addressId,
            int quantity) { }
}
