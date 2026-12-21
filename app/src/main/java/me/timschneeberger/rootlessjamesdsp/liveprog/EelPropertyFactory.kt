package me.timschneeberger.rootlessjamesdsp.liveprog

object EelPropertyFactory {
    private val typeOrder = arrayOf<IPropertyCompanion>(
        EelNumberRangeProperty,
        EelListProperty
    )

    fun create(line: String, contents: String): EelBaseProperty? {
        typeOrder.forEach { factory ->
            factory.parse(line, contents)?.let { return it }
        }
        return null
    }
}