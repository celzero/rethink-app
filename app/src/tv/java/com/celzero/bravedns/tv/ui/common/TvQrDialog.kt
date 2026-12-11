/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.common

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TV modal displaying a scannable QR code for phone handoff (support email,
 * Play Store subscription management, etc.) alongside plain-text instructions.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvQrDialog(
    title: String,
    subtitle: String,
    qrPayload: String,
    displayValue: String,
    onDismiss: () -> Unit,
    secondaryLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    val qrBitmap by produceState<ImageBitmap?>(initialValue = null, qrPayload) {
        value = withContext(Dispatchers.Default) {
            generateQrImageBitmap(qrPayload, sizePx = 320)
        }
    }

    TvSheetDialog(
        title = title,
        onDismiss = onDismiss,
        confirmLabel = secondaryLabel,
        onConfirm = onSecondaryAction,
        dismissLabel = stringResource(R.string.lbl_dismiss),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.SectionGap),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(200.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(12.dp),
            ) {
                val bmp = qrBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = title,
                        modifier = Modifier.size(176.dp),
                    )
                } else {
                    Text(
                        text = stringResource(R.string.tv_qr_generating),
                        style = MaterialTheme.typography.bodySmall,
                        color = TvColors.Background,
                    )
                }
            }

            Column(
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = displayValue,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = TvColors.Primary,
                )
            }
        }
    }
}

private fun generateQrImageBitmap(payload: String, sizePx: Int): ImageBitmap? {
    if (payload.isBlank() || sizePx <= 0) return null
    return try {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        val fg = 0xFF080C14.toInt()
        val bg = 0xFFFFFFFF.toInt()
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) fg else bg
            }
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }.asImageBitmap()
    } catch (_: Exception) {
        null
    }
}

/**
 * Returns true when an implicit [intent] resolves to a real app rather than
 * Android TV's framework stub handler.
 */
internal fun canResolveNonStubActivity(context: Context, intent: Intent): Boolean {
    val resolved = intent.resolveActivity(context.packageManager)
        ?: return false
    val pkg = resolved.packageName
    if (pkg == "com.google.android.tv.frameworkpackagestubs") return false
    return context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
}
