package org.skepsun.kototoro.parsers

import org.skepsun.kototoro.parsers.model.ContentParserSource
import tr.pulsar.novel.LNMakineCeviri
import tr.pulsar.novel.ReZeroTurkce
import tr.pulsar.novel.SunlightNovels
import tr.pulsar.novel.WebnovelOku

/**
 * KSP-equivalent factory entry point expected by Kototoro JarExtensionLoader:
 * ContentParserFactoryKt.newParser(ContentParserSource, ContentLoaderContext).
 */
internal fun ContentParserSource.newParser(context: ContentLoaderContext): ContentParser = when (this) {
    ContentParserSource.LNMAKINECEVIRI -> LNMakineCeviri(context)
    ContentParserSource.REZEROTURKCE -> ReZeroTurkce(context)
    ContentParserSource.WEBNOVELOKU -> WebnovelOku(context)
    ContentParserSource.SUNLIGHTNOVELS -> SunlightNovels(context)
}
