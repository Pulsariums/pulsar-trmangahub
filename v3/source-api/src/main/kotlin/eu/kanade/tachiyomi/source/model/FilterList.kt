package eu.kanade.tachiyomi.source.model

// Vendor notu: yalnız derleme içindir; `@Stable` (androidx.compose) anotasyonu
// binary imzayı değiştirmediği için kaldırıldı, böylece Compose bağımlılığı
// gerekmiyor. Sınıf gövdesi ve imzalar Mihon source-api ile aynı.
data class FilterList(val list: List<Filter<*>>) : List<Filter<*>> by list {

    constructor(vararg fs: Filter<*>) : this(if (fs.isNotEmpty()) fs.asList() else emptyList())

    override fun equals(other: Any?): Boolean {
        return false
    }

    override fun hashCode(): Int {
        return list.hashCode()
    }
}
