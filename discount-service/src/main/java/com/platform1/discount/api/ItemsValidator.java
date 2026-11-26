package com.platform1.discount.api;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.math.BigDecimal;
import java.util.List;

/**
 * Checks every item of an evaluate request in one pass.
 *
 * <p><b>Why not field annotations with {@code @Valid}?</b> They were correct but expensive: for 40 items Hibernate
 * Validator cascades into each element and evaluates about five constraints on it, building property-path nodes and
 * value contexts for every one, even when nothing is wrong. A JFR profile at 3,000 requests/s put 42% of the service's
 * CPU in validation, 68% of that in path and context bookkeeping and 11% in the regex (HANDBOOK, Phase 8). This
 * loop does the same checks with plain comparisons and builds a path only for an item that is actually invalid.
 *
 * <p><b>Same contract.</b> The rules, messages and paths equal those of the annotations they replace
 * ({@code @NotNull} item; {@code productId}: {@code @NotBlank} + {@code @Pattern(Ids.PATTERN)}; {@code listPrice}:
 * {@code @NotNull} + {@code @DecimalMin("0.00")} + {@code @Digits(integer = 7, fraction = 2)}), including
 * {@code @Digits}' counting of trailing zeros. {@code ItemsValidatorTest} checks that against the annotations
 * themselves on generated inputs.
 */
public class ItemsValidator implements ConstraintValidator<ValidItems, List<EvaluateRequest.Item>> {

    static final String NOT_NULL = "must not be null";
    static final String NOT_BLANK = "must not be blank";
    static final String MIN_PRICE = "must be greater than or equal to 0.00";
    static final String DIGITS = "numeric value out of bounds (<7 digits>.<2 digits> expected)";
    private static final int MAX_INTEGER_DIGITS = 7;
    private static final int MAX_FRACTION_DIGITS = 2;

    @Override
    public boolean isValid(List<EvaluateRequest.Item> items, ConstraintValidatorContext ctx) {
        if (items == null) {
            return true;   // @NotEmpty on the list reports it
        }
        boolean valid = true;
        for (int i = 0; i < items.size(); i++) {
            EvaluateRequest.Item item = items.get(i);
            if (item == null) {
                valid = fail(ctx, valid, NOT_NULL, i, null);
                continue;
            }
            String id = item.productId();
            if (id == null || id.isBlank()) {   // @NotBlank
                valid = fail(ctx, valid, NOT_BLANK, i, "productId");
            }
            if (id != null && !Ids.isValid(id)) {   // @Pattern (which, like here, accepts null)
                valid = fail(ctx, valid, Ids.MESSAGE, i, "productId");
            }
            BigDecimal price = item.listPrice();
            if (price == null) {
                valid = fail(ctx, valid, NOT_NULL, i, "listPrice");
            } else {
                if (price.signum() < 0) {
                    valid = fail(ctx, valid, MIN_PRICE, i, "listPrice");
                }
                if (!withinDigits(price)) {
                    valid = fail(ctx, valid, DIGITS, i, "listPrice");
                }
            }
        }
        return valid;
    }

    /**
     * Exactly Hibernate Validator's DigitsValidatorForNumber: digits as written, so trailing zeros DO count (1.500
     * has 3 decimals and is rejected, 1E+7 has 8 integer digits). I first assumed trailing zeros were stripped;
     * ItemsValidatorTest showed they are not.
     */
    static boolean withinDigits(BigDecimal value) {
        int integerDigits = value.precision() - value.scale();
        int fractionDigits = Math.max(value.scale(), 0);
        return integerDigits <= MAX_INTEGER_DIGITS && fractionDigits <= MAX_FRACTION_DIGITS;
    }

    private static boolean fail(ConstraintValidatorContext ctx, boolean validSoFar, String message, int index,
                                String property) {
        if (validSoFar) {
            ctx.disableDefaultConstraintViolation();
        }
        var builder = ctx.buildConstraintViolationWithTemplate(escape(message));
        if (property == null) {
            // the null element itself: the same "items[3].<list element>" path that List<@NotNull Item> produced
            builder.addContainerElementNode("<list element>", List.class, 0).inIterable().atIndex(index)
                    .addConstraintViolation();
        } else {
            builder.addPropertyNode(property).inIterable().atIndex(index).addConstraintViolation();
        }
        return false;
    }

    /** The messages are literal text, not templates: escape the characters the interpolator would act on. */
    private static String escape(String message) {
        return message.replace("\\", "\\\\").replace("{", "\\{").replace("}", "\\}").replace("$", "\\$");
    }
}
