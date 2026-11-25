package com.curtaintranslator.desktop.translation

enum class TranslationEngineType(val label: String, val subtitle: String) {
    FAST_WEB("Rápido Gratis (Web)", "Instantáneo (~150 ms) · Sin configuración"),
    OLLAMA_LOCAL("Ollama Local (IA)", "100% privado en tu RTX 5060 Ti · Alta calidad"),
    DEEPL_API("DeepL API (Clave propia)", "Calidad editorial · Requiere API key"),
}
