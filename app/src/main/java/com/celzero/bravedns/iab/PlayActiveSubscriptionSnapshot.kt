/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.iab

/**
 * Lightweight, flavor-shared snapshot of an active (`PURCHASED`) Google Play subscription
 * returned by Play Billing so recovery UI and entitlement sync logic can inspect Play state
 * without depending directly on Play Billing classes in shared `main` / `full` code.
 */
data class PlayActiveSubscriptionSnapshot(
    val purchaseToken: String,
    val productId: String,
    val productType: String,
    val accountId: String,
    val orderId: String,
    val purchaseTimeMillis: Long,
    val isAutoRenewing: Boolean,
    val isAcknowledged: Boolean
)
