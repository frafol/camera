package it.frafol.camera

import android.content.Context

/**
 * Offline catalog for Stars mode, loaded from bundled assets.
 * Stars: HYG Database v4.2 subset (CC BY-SA 4.0). Constellation lines/names:
 * d3-celestial (BSD 3-Clause). See assets/stars/ATTRIBUTION.txt and
 * tools/generate_stars_catalog.py for provenance and regeneration.
 */
object StarsCatalog {

    data class Star(
        val raHours: Double, val decDeg: Double, val magnitude: Double,
        val colorIndex: Double, val constellation: String, val name: String,
        val bayer: String = "", val flamsteed: String = "",
        /** Proper name, else Bayer/Flamsteed designation, else empty. */
        val designation: String = name
    )

    data class Constellation(
        val code: String, val name: String,
        val centerRaHours: Double, val centerDecDeg: Double,
        /** Polylines of (raHours, decDeg) vertices. */
        val lines: List<List<Pair<Double, Double>>>
    )

    data class Catalog(val stars: List<Star>, val constellations: List<Constellation>)

    @Volatile private var cached: Catalog? = null

    fun load(context: Context): Catalog {
        cached?.let { return it }
        val stars = context.assets.open("stars/stars.tsv").bufferedReader().useLines { parseStars(it) }
        val constellations = context.assets.open("stars/constellations.tsv").bufferedReader()
            .useLines { parseConstellations(it) }
        return Catalog(stars, constellations).also { cached = it }
    }

    /** Columns: ra_hours, dec_deg, mag, color_index, spectral, constellation, bayer, flamsteed, proper_name */
    fun parseStars(lines: Sequence<String>): List<Star> = lines
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 6) return@mapNotNull null
            val ra = p[0].toDoubleOrNull() ?: return@mapNotNull null
            val dec = p[1].toDoubleOrNull() ?: return@mapNotNull null
            val mag = p[2].toDoubleOrNull() ?: return@mapNotNull null
            val proper = p.getOrNull(8)?.trim().orEmpty()
            val bayer = p.getOrNull(6)?.trim().orEmpty()
            val flamsteed = p.getOrNull(7)?.trim().orEmpty()
            Star(
                raHours = ra, decDeg = dec, magnitude = mag,
                colorIndex = p[3].toDoubleOrNull() ?: 0.4,
                constellation = p[5],
                name = proper,
                bayer = bayer,
                flamsteed = flamsteed,
                designation = StarsAstro.starDesignation(proper, bayer, flamsteed, p[5])
            )
        }.toList()

    /** Columns: code, name, center_ra_hours, center_dec_deg, polylines (ra,dec;...|...) */
    fun parseConstellations(lines: Sequence<String>): List<Constellation> = lines
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 5) return@mapNotNull null
            val linesParsed = p[4].split('|').map { poly ->
                poly.split(';').mapNotNull { vertex ->
                    val xy = vertex.split(',')
                    if (xy.size != 2) null
                    else {
                        val ra = xy[0].toDoubleOrNull(); val dec = xy[1].toDoubleOrNull()
                        if (ra == null || dec == null) null else ra to dec
                    }
                }
            }.filter { it.size >= 2 }
            Constellation(
                code = p[0], name = p[1],
                centerRaHours = p[2].toDoubleOrNull() ?: return@mapNotNull null,
                centerDecDeg = p[3].toDoubleOrNull() ?: return@mapNotNull null,
                lines = linesParsed
            )
        }.toList()
}
