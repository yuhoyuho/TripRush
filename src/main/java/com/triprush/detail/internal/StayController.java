package com.triprush.detail.internal;

import com.triprush.offer.PriceCheckResult;
import com.triprush.offer.StayConditions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.function.LongSupplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HTTP entry points of API_SPEC. detail is the only module with HTTP endpoints. */
@RestController
class StayController {
    private final StayDetailService service;
    private final LongSupplier nanoClock;
    private final ApiOutcomeMetrics metrics;

    StayController(StayDetailService service, LongSupplier nanoClock, ApiOutcomeMetrics metrics) {
        this.service = service;
        this.nanoClock = nanoClock;
        this.metrics = metrics;
    }

    @GetMapping(path = "/stays/{stayId}/detail", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> detail(@PathVariable String stayId, @RequestParam(required = false) String checkIn,
            @RequestParam(required = false) String checkOut, @RequestParam(required = false) String guests,
            HttpServletRequest request) {
        long entry = RequestEntryFilter.entryNanos(request, nanoClock);
        long id = StayRequestParser.stayId(stayId);
        StayConditions conditions = StayRequestParser.conditions(checkIn, checkOut, guests);
        StayDetailService.DetailOutcome outcome = service.detail(id, conditions, entry);
        metrics.detail(outcome);
        return switch (outcome) {
            case StayDetailService.DetailOutcome.Found found ->
                    ResponseEntity.ok(ApiBodies.detail(found.stay(), found.offers(), found.reviews()));
            case StayDetailService.DetailOutcome.NotFound notFound -> error(HttpStatus.NOT_FOUND, "STAY_NOT_FOUND");
            case StayDetailService.DetailOutcome.StayUnavailable unavailable ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, "STAY_DATA_UNAVAILABLE");
            case StayDetailService.DetailOutcome.PastCheckIn past -> pastCheckIn();
        };
    }

    @PostMapping(path = "/stays/{stayId}/price-check", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> priceCheck(@PathVariable String stayId, @RequestBody(required = false) byte[] body,
            HttpServletRequest request) {
        long entry = RequestEntryFilter.entryNanos(request, nanoClock);
        long id = StayRequestParser.stayId(stayId);
        StayRequestParser.PriceCheckRequest parsed = StayRequestParser.priceCheck(body);
        StayDetailService.PriceCheckOutcome outcome =
                service.priceCheck(id, parsed.conditions(), parsed.selection(), parsed.displayedPrice(), entry);
        metrics.priceCheck(outcome);
        return switch (outcome) {
            case StayDetailService.PriceCheckOutcome.Checked checked -> ResponseEntity
                    .status(status(checked.result())).body(ApiBodies.priceCheck(checked.result()));
            case StayDetailService.PriceCheckOutcome.NotFound notFound -> error(HttpStatus.NOT_FOUND, "STAY_NOT_FOUND");
            case StayDetailService.PriceCheckOutcome.StayUnavailable unavailable ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, "STAY_DATA_UNAVAILABLE");
            case StayDetailService.PriceCheckOutcome.PastCheckIn past -> pastCheckIn();
        };
    }

    private static HttpStatus status(PriceCheckResult result) {
        return switch (result) {
            case PriceCheckResult.InvalidSelection invalid -> HttpStatus.BAD_REQUEST;
            case PriceCheckResult.Unavailable unavailable -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.OK;
        };
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(new ApiBodies.Error(code));
    }

    private static ResponseEntity<Object> pastCheckIn() {
        return ResponseEntity.badRequest().body(new ApiBodies.InvalidRequest("INVALID_REQUEST",
                List.of(new Violation("checkIn", "CHECK_IN_IN_PAST"))));
    }
}
