package io.github.ttbox.kodifin.ui.text

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.toUiText

/** Écriture locale impossible (stockage plein ou abîmé, Keystore indisponible). */
internal fun saveErrorText(e: Exception): UiText =
    UiText.Res(R.string.config_save_failed, e.toUiText(UiText.Res(R.string.transfer_error_io_generic)))
