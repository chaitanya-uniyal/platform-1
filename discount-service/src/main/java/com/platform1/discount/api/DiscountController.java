package com.platform1.discount.api;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Thin on purpose: validation here, all logic in {@link EvaluationService}. */
@RestController
@RequestMapping("/v1/discounts")
public class DiscountController {

    private final EvaluationService service;

    public DiscountController(EvaluationService service) {
        this.service = service;
    }

    @PostMapping("/evaluate")
    public EvaluateResponse evaluate(@Valid @RequestBody EvaluateRequest request) {
        return service.evaluate(request);
    }
}
