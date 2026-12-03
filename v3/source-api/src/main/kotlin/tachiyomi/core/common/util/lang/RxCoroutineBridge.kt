package tachiyomi.core.common.util.lang

import rx.Observable

/**
 * Mihon `core/common` içindeki Rx→coroutine köprüsünün derleme kopyası.
 * Modül compileOnly tüketildiği için çalışma anında host sınıfı kullanılır.
 */
suspend fun <T> Observable<T>.awaitSingle(): T =
    throw UnsupportedOperationException("vendor stub: host sağlar")
