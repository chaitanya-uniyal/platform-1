package com.platform1.discount.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/**
 * Differential test: the hand-written {@link ItemsValidator} must report exactly what the field annotations it
 * replaced report (same paths, same messages), on generated requests and on the edge cases of each rule. The old
 * annotations live on, unchanged, in {@link Annotated} below, so this test is the definition of "same contract".
 */
class ItemsValidatorTest {

    /** The request as it was before Phase 8 (commit 01bfebb): annotations plus a @Valid cascade. */
    record Annotated(
            @NotBlank @Pattern(regexp = Ids.PATTERN, message = Ids.MESSAGE) String userId,
            @NotEmpty @Size(max = EvaluateRequest.MAX_ITEMS) List<@NotNull @Valid Item> items) {
        record Item(
                @NotBlank @Pattern(regexp = Ids.PATTERN, message = Ids.MESSAGE) String productId,
                @NotNull @DecimalMin("0.00") @Digits(integer = 7, fraction = 2) BigDecimal listPrice) {}
    }

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    private static final String[] IDS = {"p1", "sku-123", "promo-sku-1", "a.b:c_d-e", "x".repeat(64), "x".repeat(65),
        "", " ", "  ", "a b", "p\u0000", "é", "tab\t", "semi;colon", null};
    private static final BigDecimal[] PRICES = {bd("0"), bd("0.00"), bd("19.99"), bd("1.5"), bd("1.500"), bd("100.0000"),
        bd("-0.01"), bd("-1"), bd("1.005"), bd("9999999.99"), bd("1234567.891"), bd("12345678"), bd("1E+6"),
        bd("1E+7"), bd("0.001"), bd("-0.00"), null};

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    private static Set<String> violations(Object request) {
        return VALIDATOR.validate(request).stream()
                .map(v -> v.getPropertyPath() + " | " + v.getMessage())
                .collect(Collectors.toSet());
    }

    private static void assertSame(List<String[]> spec) {
        List<EvaluateRequest.Item> now = new ArrayList<>();
        List<Annotated.Item> before = new ArrayList<>();
        for (String[] s : spec) {
            if (s == null) {
                now.add(null);
                before.add(null);
            } else {
                BigDecimal price = s[1] == null ? null : new BigDecimal(s[1]);
                now.add(new EvaluateRequest.Item(s[0], price));
                before.add(new Annotated.Item(s[0], price));
            }
        }
        Set<String> expected = violations(new Annotated("u1", before));
        assertThat(violations(new EvaluateRequest("u1", now))).as("items %s", spec.stream()
                .map(s -> s == null ? "null" : "[" + s[0] + ", " + s[1] + "]").toList()).isEqualTo(expected);
    }

    @Test
    void everyEdgeCaseOfEachRuleMatchesTheAnnotations() {
        for (String id : IDS) {
            for (BigDecimal price : PRICES) {
                assertSame(List.<String[]>of(new String[] {id, price == null ? null : price.toString()}));
            }
        }
        List<String[]> withNull = new ArrayList<>();
        withNull.add(new String[] {"p1", "1.00"});
        withNull.add(null);
        assertSame(withNull);
    }

    @Test
    void generatedRequestsMatchTheAnnotations() {
        Random rnd = new Random(20261126L);
        for (int n = 0; n < 3_000; n++) {
            int size = rnd.nextInt(EvaluateRequest.MAX_ITEMS + 6);   // includes empty and too many
            List<String[]> spec = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                if (rnd.nextInt(60) == 0) {
                    spec.add(null);
                } else {
                    BigDecimal price = rnd.nextInt(3) == 0 ? PRICES[rnd.nextInt(PRICES.length)]
                            : BigDecimal.valueOf(rnd.nextInt(2_000_000_000) - 100, rnd.nextInt(4));
                    String id = rnd.nextInt(3) == 0 ? IDS[rnd.nextInt(IDS.length)] : "sku-" + rnd.nextInt(10_000);
                    spec.add(new String[] {id, price == null ? null : price.toPlainString()});
                }
            }
            assertSame(spec);
        }
    }

    @Test
    void idsCheckEqualsTheRegex() {
        java.util.regex.Pattern regex = java.util.regex.Pattern.compile(Ids.PATTERN);
        String alphabet = "aZ09._:-" + " \t\u0000é;/@+";
        Random rnd = new Random(7L);
        for (int n = 0; n < 20_000; n++) {
            StringBuilder sb = new StringBuilder();
            int len = rnd.nextInt(70);
            for (int i = 0; i < len; i++) {
                sb.append(rnd.nextInt(6) == 0 ? alphabet.charAt(rnd.nextInt(alphabet.length()))
                        : (char) ('a' + rnd.nextInt(26)));
            }
            String s = sb.toString();
            assertThat(Ids.isValid(s)).as("'%s'", s).isEqualTo(regex.matcher(s).matches());
        }
    }
}
