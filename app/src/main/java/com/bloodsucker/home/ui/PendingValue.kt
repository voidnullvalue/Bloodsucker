package com.bloodsucker.home.ui

/** A presentation-only desired value. An unrelated or stale report must not
 * extend its deadline; the next user action replaces the entire request. */
internal data class PendingValue<T>(val value: T, val deadline: Long) {
    fun unconfirmed(reported: T?): Boolean = reported != value
}
