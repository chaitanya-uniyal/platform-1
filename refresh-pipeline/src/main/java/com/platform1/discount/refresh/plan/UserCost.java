package com.platform1.discount.refresh.plan;

/** One user, in key order, with the number of order rows a refresh reads for it. */
public record UserCost(String userId, long orders) {
}
