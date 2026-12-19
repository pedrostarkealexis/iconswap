/*
 * Copyright 2026 Monochrome Icon Patches
 *
 * Universal Morphe patch that converts an app's adaptive launcher icon into a
 * black-and-white Material You style icon (white background, black glyph).
 */

package app.monochrome.patches

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.listDecodableFiles
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.xml.ResourceXml
import app.morphe.patcher.xml.XmlElement
import java.util.logging.Logger

private val logger = Logger.getLogger("app.morphe.patches.MonochromeIconPatch")

private const val WHITE_BACKGROUND = "@android:color/white"
private const val BLACK = "#FF000000"
private const val MONOCHROME_PREFIX = "morphe_monochrome_"
private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

private val RESOURCE_REFERENCE = Regex("^@([a-z][a-z0-9_]*)/([A-Za-z0-9_.]+)$")

private val COLOR_ATTRIBUTES = listOf(
    "android:fillColor",
    "android:strokeColor",
    "android:color",
    "android:tint",
    "android:startColor",
    "android:centerColor",
    "android:endColor",
)

internal data class ResourceReference(val type: String, val name: String) {
    val key: String get() = "$type/$name"

    fun newDrawableName(): String = "$MONOCHROME_PREFIX${type}_$name"

    companion object {
        fun parse(value: String?): ResourceReference? {
            val match = RESOURCE_REFERENCE.matchEntire(value ?: return null) ?: return null
            return ResourceReference(match.groupValues[1], match.groupValues[2])
        }
    }
}

/**
 * Creates black-tinted copies of drawables referenced by the monochrome / foreground layer.
 *
 * Vector and bitmap XML drawables are copied with `android:tint="#FF000000"`, raster drawables get
 * a `<bitmap android:tint="#FF000000">` wrapper and other XML drawables (layer-list, shape, ...)
 * have their colors rewritten to black. Copies keep the qualifier directory of the original.
 */
private class MonochromeResourceFactory {
    private val created = mutableMapOf<String, String>()
    private val inProgress = mutableSetOf<String>()

    /**
     * @return The reference of the black-tinted copy, or null if the reference cannot be converted.
     */
    fun monochromize(referenceValue: String?): String? {
        val reference = ResourceReference.parse(referenceValue) ?: return null
        if (reference.type != "drawable" && reference.type != "mipmap") return null
        if (reference.name.startsWith(MONOCHROME_PREFIX)) return null

        created[reference.key]?.let { return it }
        if (!inProgress.add(reference.key)) return null

        try {
            val newName = reference.newDrawableName()
            val newReference = "@drawable/$newName"
            val xmlPaths = listDecodableFiles("res/${reference.type}*/${reference.name}.xml")

            if (xmlPaths.isNotEmpty()) {
                var copied = 0
                for (sourcePath in xmlPaths) {
                    val targetPath = sourcePath.substringBeforeLast('/') + "/$newName.xml"
                    copyAndTintXml(sourcePath, targetPath)
                    copied++
                }
                if (copied == 0) return null
            } else {
                createBitmapWrapper(reference, newName)
            }

            created[reference.key] = newReference
            return newReference
        } finally {
            inProgress.remove(reference.key)
        }
    }

    private fun copyAndTintXml(sourcePath: String, targetPath: String) {
        resourceXml(sourcePath).use { source ->
            val rootTag = source.root.tag
            val targetFile = resourceFile(targetPath, false)
            targetFile.parentFile.mkdirs()
            targetFile.writeText(
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                    "<$rootTag xmlns:android=\"$ANDROID_NS\"/>\n"
            )

            resourceXml(targetPath).use { target ->
                target.root.copyAttributesFrom(source.root)
                source.root.children.forEach { target.root.appendCopy(it) }

                when (rootTag) {
                    "vector", "bitmap" -> target.root.setAttribute("android:tint", BLACK)
                    else -> forceBlack(target.root)
                }
            }
        }
    }

    private fun forceBlack(root: XmlElement) {
        for (element in root.elements()) {
            if (element.tag == "vector" || element.tag == "bitmap") {
                element.setAttribute("android:tint", BLACK)
            }
            for (attributeName in COLOR_ATTRIBUTES) {
                if (element.hasAttribute(attributeName)) {
                    element.setAttribute(attributeName, BLACK)
                }
            }
            val drawable = element.attribute("android:drawable")
            if (drawable != null && drawable.startsWith("@")) {
                monochromize(drawable)?.let { element.setAttribute("android:drawable", it) }
            }
        }
    }

    private fun createBitmapWrapper(reference: ResourceReference, newName: String) {
        val target = resourceFile("res/drawable/$newName.xml", false)
        target.parentFile.mkdirs()
        target.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<bitmap xmlns:android=\"$ANDROID_NS\" " +
                "android:src=\"@${reference.type}/${reference.name}\" " +
                "android:tint=\"$BLACK\"/>\n"
        )
    }
}

private fun isLauncherComponent(element: XmlElement): Boolean =
    element.children("intent-filter").any { filter ->
        filter.children("category").any {
            it.attribute("android:name") == "android.intent.category.LAUNCHER"
        }
    }

private fun collectLauncherIconReferences(manifest: ResourceXml): List<String> {
    val references = mutableListOf<String>()

    fun addIconAttributes(element: XmlElement) {
        for (attributeName in listOf("android:icon", "android:roundIcon")) {
            element.attribute(attributeName)?.let(references::add)
        }
    }

    val application = manifest.elements("application").firstOrNull()
        ?: throw PatchException("AndroidManifest.xml has no <application> element")

    addIconAttributes(application)
    manifest.elements("activity").forEach { activity ->
        if (isLauncherComponent(activity)) addIconAttributes(activity)
    }
    manifest.elements("activity-alias").forEach { alias ->
        if (isLauncherComponent(alias)) addIconAttributes(alias)
    }

    return references
}

/**
 * Converts one adaptive-icon XML file in place.
 *
 * The background is replaced with opaque white and the foreground with a black-tinted copy of the
 * monochrome layer (or of the foreground layer when the app has no monochrome layer).
 */
private fun convertAdaptiveIcon(path: String, factory: MonochromeResourceFactory): Boolean {
    resourceXml(path).use { icon ->
        if (icon.root.tag != "adaptive-icon") return false

        val foreground = icon.root.children("foreground").firstOrNull()
        val monochrome = icon.root.children("monochrome").firstOrNull()
        val sourceReference = monochrome?.attribute("android:drawable")
            ?: foreground?.attribute("android:drawable")
            ?: return false

        val blackReference = factory.monochromize(sourceReference) ?: return false

        val background = icon.root.children("background").firstOrNull()
            ?: icon.root.insertChild(0, "background")
        background.removeChildren()
        background.setAttribute("android:drawable", WHITE_BACKGROUND)

        val newForeground = foreground ?: icon.root.appendChild("foreground")
        newForeground.removeChildren()
        newForeground.setAttribute("android:drawable", blackReference)

        return true
    }
}

val monochromeIconPatch = patch(
    name = "Monochrome icon",
    description = "Turns the launcher icon of the app into a black-and-white Material You style icon: " +
        "white background with the app's monochrome glyph (or foreground icon when no monochrome " +
        "layer exists) in black. Works with any app that uses an adaptive launcher icon.",
    default = false,
) {
    execute {
        val iconReferences = mutableListOf<String>()
        resourceXml("AndroidManifest.xml").use { manifest ->
            iconReferences += collectLauncherIconReferences(manifest)
        }

        val parsedReferences = iconReferences
            .mapNotNull(ResourceReference::parse)
            .filter { it.type != "android" }
            .distinctBy { it.key }

        val factory = MonochromeResourceFactory()
        val processedFiles = mutableSetOf<String>()
        val convertedFiles = mutableListOf<String>()

        for (reference in parsedReferences) {
            val iconPaths = listDecodableFiles("res/${reference.type}*/${reference.name}.xml")
            for (path in iconPaths) {
                if (!processedFiles.add(path)) continue
                if (convertAdaptiveIcon(path, factory)) {
                    convertedFiles += path
                    logger.info("Converted launcher icon: $path")
                }
            }
        }

        if (convertedFiles.isEmpty()) {
            val checked = parsedReferences.joinToString { "@${it.type}/${it.name}" }
            throw PatchException(
                "No adaptive launcher icon with a monochrome or foreground layer was found" +
                    if (checked.isNotEmpty()) " (checked: $checked)" else ""
            )
        }

        logger.info("Monochrome icon: converted ${convertedFiles.size} launcher icon file(s)")
    }
}
