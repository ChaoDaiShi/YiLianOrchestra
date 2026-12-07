package com.yilian.orchestra

import java.io.IOException
import org.json.JSONException

internal sealed interface Delivery<out T> {
    data class Applied<T>(val value: T) : Delivery<T>
    data class Rejected(val status: Int, val detail: String) : Delivery<Nothing>
    data object Deferred : Delivery<Nothing>
}

internal suspend fun <T> deliverPending(post: suspend () -> T): Delivery<T> = try {
    Delivery.Applied(post())
} catch (error: AccountAccessError) {
    throw error
} catch (error: ApiException) {
    if (error.status in 400..499 && error.status !in setOf(408, 425, 429)) {
        Delivery.Rejected(error.status, error.detail)
    } else {
        Delivery.Deferred
    }
} catch (_: IOException) {
    Delivery.Deferred
} catch (_: JSONException) {
    Delivery.Deferred
}
