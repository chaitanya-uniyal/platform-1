package com.platform1.discount.api;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.math.BigDecimal;
import java.util.List;
import org.hibernate.validator.constraintvalidation.HibernateConstraintValidatorContext;
import org.hibernate.validator.messageinterpolation.ExpressionLanguageFeatureLevel;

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
 * {@code @Digits}' counting of trailing zeros, {@code @NotBlank}'s {@code trim()}, and messages in the request's locale.
 * {@code ItemsValidatorTest} checks that against the annotations themselves on generated inputs, in two locales.
 */
public class ItemsValidator implements ConstraintValidator<ValidItems, List<EvaluateRequest.Item>> {

    // The annotations' own message keys, not their English text: the interpolator resolves them in the request's
    // locale (Accept-Language), as it did for the annotations. The first version used the English literals, so a
    // German client got German userId errors but English item errors (found in the Phase 8 review).
    static final String NOT_NULL = "{jakarta.validation.constraints.NotNull.message}";
    static final String NOT_BLANK = "{jakarta.validation.constraints.NotBlank.message}";
    static final String MIN_PRICE = "{jakarta.validation.constraints.DecimalMin.message}";
    static final String DIGITS = "{jakarta.validation.constraints.Digits.message}";
    private static final String MIN_PRICE_VALUE = "0.00";
    private static final int MAX_INTEGER_DIGITS = 7;
    private static final int MAX_FRACTION_DIGITS = 2;

    @Override
    public boolean isValid(List<EvaluateRequest.Item> items, ConstraintValidatorContext ctx) {
        if (items == null) {
            return true;   // @NotEmpty on the list reports it
        }
        // what the DecimalMin and Digits messages refer to: {value}, ${inclusive}, {integer}, {fraction}
        ctx.unwrap(HibernateConstraintValidatorContext.class)
                .addMessageParameter("value", MIN_PRICE_VALUE)
                .addExpressionVariable("inclusive", true)
                .addMessageParameter("integer", MAX_INTEGER_DIGITS)
                .addMessageParameter("fraction", MAX_FRACTION_DIGITS);
        boolean valid = true;
        for (int i = 0; i < items.size(); i++) {
            EvaluateRequest.Item item = items.get(i);
            if (item == null) {
                valid = fail(ctx, valid, NOT_NULL, i, null);
                continue;
            }
            String id = item.productId();
            // @NotBlank exactly: Hibernate Validator tests trim(), which strips chars <= U+0020 (NUL included) and
            // no Unicode spaces; String.isBlank() differs on both (found in the Phase 8 review)
            if (id == null || id.trim().isEmpty()) {
                valid = fail(ctx, valid, NOT_BLANK, i, "productId");
            }
            if (id != null && !Ids.isValid(id)) {   // @Pattern (which, like here, accepts null)
                valid = fail(ctx, valid, Ids.MESSAGE, i, "productId");   // a template, as in @Pattern(message = ...)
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

    private static boolean fail(ConstraintValidatorContext ctx, boolean validSoFar, String template, int index,
                                String property) {
        if (validSoFar) {
            ctx.disableDefaultConstraintViolation();
        }
        // Expression Language is off for custom violations by default; the DecimalMin message needs it for its
        // ${inclusive ? ...}. VARIABLES is the narrowest level: only the variables set above, nothing from the request.
        var builder = ctx.unwrap(HibernateConstraintValidatorContext.class)
                .buildConstraintViolationWithTemplate(template)
                .enableExpressionLanguage(ExpressionLanguageFeatureLevel.VARIABLES);
        if (property == null) {
            // the null element itself: the same "items[3].<list element>" path that List<@NotNull Item> produced
            builder.addContainerElementNode("<list element>", List.class, 0).inIterable().atIndex(index)
                    .addConstraintViolation();
        } else {
            builder.addPropertyNode(property).inIterable().atIndex(index).addConstraintViolation();
        }
        return false;
    }
}
