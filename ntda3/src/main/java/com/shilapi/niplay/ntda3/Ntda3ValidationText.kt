package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation

internal object Ntda3ValidationText {
    fun forError(context: Context, error: ManualHotspotValidation.Error): String = context.getString(
        when (error) {
            ManualHotspotValidation.Error.EMPTY_NAME -> R.string.niplay_router_name_required
            ManualHotspotValidation.Error.LONG_NAME -> R.string.niplay_router_name_too_long
            ManualHotspotValidation.Error.INVALID_CHARACTER -> R.string.niplay_router_invalid_character
            ManualHotspotValidation.Error.PASSWORD_LENGTH -> R.string.niplay_router_password_length
        },
    )
}
