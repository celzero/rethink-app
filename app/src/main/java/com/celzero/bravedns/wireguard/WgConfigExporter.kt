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
package com.celzero.bravedns.wireguard

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.journeyapps.barcodescanner.BarcodeEncoder

/**
 * Formats WireGuard [Config] instances for `.conf` file export and encodes them as QR bitmaps.
 */
object WgConfigExporter {
    const val MAX_QR_PAYLOAD_BYTES = 2953
    // ZXing emits a UTF-8 ECI header (12 bits) when CHARACTER_SET is set to UTF-8,
    // reducing Version 40-L byte capacity by 2 bytes compared to pure ASCII (no ECI).
    private const val UTF8_ECI_OVERHEAD_BYTES = 2

    private val INVALID_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")
    private val CONSECUTIVE_UNDERSCORES = Regex("_+")

    /** Serializes [config] into standard wg-quick `.conf` text. */
    fun formatConfigForExport(config: Config): String = config.toWgQuickString()

    /** Produces a safe `.conf` filename from [name], falling back to `wg<id>.conf` if blank. */
    fun sanitizeFileName(name: String, id: Int): String {
        var cleaned = name
            .replace(INVALID_FILENAME_CHARS, "_")
            .replace(CONSECUTIVE_UNDERSCORES, "_")
            .trim('_', '.')
        if (cleaned.endsWith(".conf", ignoreCase = true)) {
            cleaned = cleaned.dropLast(5).trimEnd('_', '.')
        }
        val base = cleaned.ifBlank { "wg$id" }
        return "$base.conf"
    }

    private fun requiresUtf8Charset(content: String): Boolean = content.any { it.code > 0x7F }

    /**
     * Returns true if [content] is non-blank and fits within [MAX_QR_PAYLOAD_BYTES] bytes,
     * accounting for UTF-8 ECI overhead when non-ASCII characters are present.
     */
    fun isWithinQrLimit(content: String): Boolean {
        if (content.isBlank()) return false
        val overhead = if (requiresUtf8Charset(content)) UTF8_ECI_OVERHEAD_BYTES else 0
        return content.toByteArray(Charsets.UTF_8).size + overhead <= MAX_QR_PAYLOAD_BYTES
    }

    /** Encodes [content] as a square QR [Bitmap] of [sizePx], or returns `null` if invalid/oversized. */
    fun generateQrBitmap(content: String, sizePx: Int = 768): Bitmap? {
        if (!isWithinQrLimit(content) || sizePx <= 0) return null
        val hints = buildMap {
            if (requiresUtf8Charset(content)) {
                put(EncodeHintType.CHARACTER_SET, "UTF-8")
            }
            put(EncodeHintType.MARGIN, 2)
        }
        return try {
            BarcodeEncoder().encodeBitmap(
                content,
                BarcodeFormat.QR_CODE,
                sizePx,
                sizePx,
                hints
            )
        } catch (_: Exception) {
            null
        }
    }
}
