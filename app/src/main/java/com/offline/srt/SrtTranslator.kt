package com.offline.srt

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.tasks.await

data class TranslateLangOption(val code: String, val label: String)

object SrtTranslator {
    val supportedLanguages = listOf(
        TranslateLangOption(TranslateLanguage.VIETNAMESE, "Tiếng Việt"),
        TranslateLangOption(TranslateLanguage.ENGLISH, "Tiếng Anh"),
        TranslateLangOption(TranslateLanguage.CHINESE, "Tiếng Trung"),
        TranslateLangOption(TranslateLanguage.JAPANESE, "Tiếng Nhật"),
        TranslateLangOption(TranslateLanguage.KOREAN, "Tiếng Hàn"),
        TranslateLangOption(TranslateLanguage.FRENCH, "Tiếng Pháp"),
        TranslateLangOption(TranslateLanguage.GERMAN, "Tiếng Đức"),
        TranslateLangOption(TranslateLanguage.SPANISH, "Tiếng Tây Ban Nha"),
        TranslateLangOption(TranslateLanguage.THAI, "Tiếng Thái"),
        TranslateLangOption(TranslateLanguage.RUSSIAN, "Tiếng Nga"),
        TranslateLangOption(TranslateLanguage.INDONESIAN, "Tiếng Indonesia")
    )

    suspend fun getDownloadedLanguageCodes(): Set<String> {
        val models = RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java).await()
        return models.map { it.language }.toSet()
    }

    suspend fun downloadLanguagePack(langCode: String) {
        val model = TranslateRemoteModel.Builder(langCode).build()
        RemoteModelManager.getInstance().download(model, DownloadConditions.Builder().build()).await()
    }

    suspend fun deleteLanguagePack(langCode: String) {
        val model = TranslateRemoteModel.Builder(langCode).build()
        RemoteModelManager.getInstance().deleteDownloadedModel(model).await()
    }

    suspend fun translateSegmentsToBilingual(
        segments: List<SrtSegment>, sourceLangCode: String, targetLangCode: String,
        bilingualMode: Boolean, originalFirst: Boolean, isCancelled: () -> Boolean,
        onStatus: (String, Int) -> Unit
    ): List<SrtSegment> {
        if (segments.isEmpty()) return emptyList()
        var resolvedSource = sourceLangCode
        if (resolvedSource == "auto") {
            onStatus("Đang tự nhận diện ngôn ngữ gốc...", 2)
            val sampleText = segments.take(5).joinToString(" ") { it.text }.take(500)
            val identifier = LanguageIdentification.getClient()
            try {
                val detected = identifier.identifyLanguage(sampleText).await()
                resolvedSource = TranslateLanguage.fromLanguageTag(detected) ?: TranslateLanguage.ENGLISH
            } finally { identifier.close() }
        }
        if (resolvedSource == targetLangCode) return segments

        val translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(resolvedSource).setTargetLanguage(targetLangCode).build()
        )
        try {
            onStatus("Đang nạp gói ngôn ngữ Offline ($resolvedSource -> $targetLangCode)...", 5)
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            val result = mutableListOf<SrtSegment>()
            val total = segments.size
            for ((i, seg) in segments.withIndex()) {
                if (isCancelled()) throw InterruptedException("Đã hủy dịch SRT")
                val orig = seg.text.trim()
                val translated = if (orig.isNotEmpty()) translator.translate(orig).await().trim() else ""
                val finalText = when {
                    !bilingualMode -> translated.ifEmpty { orig }
                    translated.isEmpty() || translated.equals(orig, ignoreCase = true) -> orig
                    originalFirst -> "$orig\n$translated"
                    else -> "$translated\n$orig"
                }
                result.add(seg.copy(text = finalText))
                onStatus("Đang dịch phụ đề Offline (${i + 1}/$total)...", 5 + (((i + 1) * 95) / total))
            }
            return result
        } finally { translator.close() }
    }
}
