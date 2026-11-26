package com.platform1.discount.api;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Every item of an evaluate request is valid: the same rules, messages and error paths ({@code items[3].listPrice})
 * as {@code List<@NotNull @Valid Item>} with field annotations, checked by one loop instead of the validator engine's
 * per-element cascade (Phase 8: that cascade was 42% of the CPU of a 40-item request). See {@link ItemsValidator}.
 */
@Documented
@Constraint(validatedBy = ItemsValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidItems {
    String message() default "invalid items";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
