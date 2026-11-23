# Initiative 1, Phase 2: The core read API

## Purpose
`POST /v1/discounts/evaluate`: given a user and up to 50 items (productId, listPrice), return per item the
list price, discount percent, final price, the winning rule and a reason string. The `experiment` field is
omitted until Phase 6.

## Production problem it mirrors
Every product card needs a discounted price within a tens-of-milliseconds budget, and product wants to tune
discounts without deploys. So: rules are data, evaluation is pure CPU, money is exact.

## Design
- **Strategy pattern**: one `DiscountRule` class per `RuleType` (`CampaignOverrideRule`, `FirstOrderRule`,
  `RepeatTierRule`). `RulesEngine` stays unchanged when a type is added.
- **Precedence = enum order**: campaign override, first-order, repeat tier, none. Winner takes all, no stacking.
  Priority breaks ties inside one type. Result is clamped to `discount.max-percent` (default 50) and the reason
  gets "(capped)", so a bad rule cannot give away more than the ceiling.
- **Rules as data** (`DiscountRuleDefinition`: type, JSON-like params, priority, active window, enabled). Params from
  data can be malformed, so a bad param throws instead of silently mis-discounting.
- **Money**: `BigDecimal` only. The discount *amount* is rounded to cents HALF_UP and subtracted from the list
  price, so list - discount = final holds exactly. Input is limited to 2 decimals, so nothing is rounded on the way in.
- **Unknown user = new user** (`Entitlement.initial`), consistent with Phase 1.
- **One entitlement lookup per request**, not per item (same user for all items): the shape Phase 3's batching extends.
- **Ports**: `EntitlementReader`, `RuleCatalog`. Temporary in-memory/in-code adapters until Phase 3.

## Alternatives rejected
- Stacking discounts with a cap: harder to explain to customers and to audit; precedence is what the plan specifies.
- `double` for prices: 0.1 is not representable; errors accumulate over 40 items.
- Rounding the final price instead of the discount amount: can break list - discount = final.
- A rules DSL/engine library (Drools etc.): heavy for three rule types; the plan asks for the strategy pattern.

## How to run
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
$JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar
curl -s -X POST localhost:8080/v1/discounts/evaluate -H 'Content-Type: application/json' \
  -d '{"userId":"u1","items":[{"productId":"p1","listPrice":19.99}]}'
```
(Note: plain `java` on this machine is 17; use `$JAVA_HOME/bin/java`.)

## How to verify (run 2026-11-23)
- `mvn -B verify`: `Tests run: 53, Failures: 0` (10 engine, 8 pricing, 12 API, 23 domain/smoke).
- Real run: 19.99 at 20% -> 15.99; `promo-sku-1` at 30% (campaign override) -> 70.00; price -5 -> 400 problem+json
  naming `items[0].listPrice`; log showed "Commencing graceful shutdown" on SIGTERM.
- A first test run caught my own wrong expectation (0.05 at 50% gives final 0.02, since the 0.025 discount rounds
  up to 0.03). The code was right; the test expectation was fixed.

## What can go wrong
- A rule row with a bad param throws -> 500 for users it would match. Phase 3's catalog should validate on load.
- Rules with the same type and same priority tie: order is then undefined. Product must set distinct priorities (to enforce at rule-write time in Phase 3).
- No auth on the endpoint: it is an internal service called by the catalog; network policy/mTLS is out of scope here.

## Where it differs from production
Rules and entitlements are synthetic in-memory defaults; no real catalog traffic; no auth.

## Interview questions
- Why strategy pattern and fixed precedence? How do you add a rule type?
- Why BigDecimal, and why round the discount amount rather than the final price?
- What does the discount cap protect against?
- Why return problem+json and hide internals on 500?
- Why validate list size and price precision at the edge?
