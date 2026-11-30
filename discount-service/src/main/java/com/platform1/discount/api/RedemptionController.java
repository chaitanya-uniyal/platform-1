package com.platform1.discount.api;

import com.platform1.discount.budget.RedeemCommand;
import com.platform1.discount.budget.RedemptionOutcome;
import com.platform1.discount.budget.RedemptionService;
import com.platform1.discount.budget.RejectionReason;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Maps outcomes to HTTP, nothing more. The idempotency key travels in the {@code Idempotency-Key} header (the
 * convention used by Stripe and the IETF httpapi draft), so a client can retry the exact same request safely.
 *
 * <p>No class-level {@code @Validated}: Spring MVC 6.1+ validates the {@code @Pattern} on the header itself and
 * reports a 400. With {@code @Validated}, an AOP proxy throws ConstraintViolationException instead (that was a
 * 500 here before the fix).
 */
@RestController
@RequestMapping("/v1/redemptions")
public class RedemptionController {

    static final String KEY_HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final RedemptionService service;

    public RedemptionController(RedemptionService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<?> redeem(
            @RequestHeader(KEY_HEADER) @Pattern(regexp = "[A-Za-z0-9._:-]{8,128}") String key,
            @Valid @RequestBody RedeemRequest body) {
        RedemptionOutcome outcome = service.redeem(new RedeemCommand(key, body.userId(), body.campaignId(), body.amount()));
        return switch (outcome) {
            // No Location header: there is no GET /v1/redemptions/{id} in the plan's scope, and pointing at a 404 is worse
            // than omitting it. The body carries redemptionId.
            case RedemptionOutcome.Created c -> ResponseEntity.status(HttpStatus.CREATED)
                    .body(RedemptionResponse.of(c.redemption()));
            case RedemptionOutcome.Replayed r -> ResponseEntity.ok()
                    .header(REPLAYED_HEADER, "true")
                    .body(RedemptionResponse.of(r.redemption()));
            case RedemptionOutcome.KeyConflict k -> problem(HttpStatus.CONFLICT, "Idempotency key reused",
                    "This Idempotency-Key was already used for a different request.", null);
            case RedemptionOutcome.Rejected rej -> switch (rej.reason()) {
                case CAMPAIGN_NOT_FOUND -> problem(HttpStatus.NOT_FOUND, "Campaign not found", "No such campaign.", rej.reason());
                case LEDGER_UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE, "Budget ledger unavailable",
                        "Nothing was spent; retry later.", rej.reason());
                default -> problem(HttpStatus.UNPROCESSABLE_ENTITY, "Redemption rejected", "The discount cannot be spent.", rej.reason());
            };
        };
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String title, String detail, RejectionReason reason) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setTitle(title);
        if (reason != null) {
            p.setProperty("reason", reason.name());
        }
        return ResponseEntity.status(status).body(p);
    }
}
