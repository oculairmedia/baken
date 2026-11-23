package com.letta.mobile.desktop.brand

import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Sizes packed into the Windows .ico: the shell picks the nearest for each DPI and view. */
private val ICO_SIZES = listOf(16, 20, 24, 32, 40, 48, 64, 96, 128, 256)

/** The macOS .icns entries (OSType to pixel size); every entry holds PNG data. */
private val ICNS_ENTRIES = listOf(
    "icp4" to 16,
    "icp5" to 32,
    "icp6" to 64,
    "ic07" to 128,
    "ic08" to 256,
    "ic09" to 512,
    "ic10" to 1024,
)

private const val PNG_SIZE = 512
private const val ICO_HEADER_BYTES = 6
private const val ICO_ENTRY_BYTES = 16
private const val ICO_MAX_DIRECT_SIZE = 256
private const val ICO_BITS_PER_PIXEL = 32
private const val ICNS_HEADER_BYTES = 8

/**
 * Renders the brand SVG into the desktop installer icons: `<svg> <png> <ico> <icns>`.
 * Run through `./gradlew :desktop:renderBrandIcons`, which passes the paths from
 * branding/brand.properties; the output is committed.
 */
fun main(args: Array<String>) {
    require(args.size == 4) { "usage: <svg> <png> <ico> <icns>" }
    val (svg, png, ico, icns) = args.map(::File)
    val svgBytes = svg.readBytes()
    val render = { size: Int -> renderPng(svgBytes, size) }
    png.parentFile.mkdirs()
    png.writeBytes(render(PNG_SIZE))
    ico.writeBytes(encodeIco(ICO_SIZES.map { it to render(it) }))
    icns.writeBytes(encodeIcns(ICNS_ENTRIES.map { (type, size) -> type to render(size) }))
    println("Rendered ${png.name}, ${ico.name} and ${icns.name} from ${svg.name}")
}

private fun renderPng(svg: ByteArray, size: Int): ByteArray {
    val dom = SVGDOM(Data.makeFromBytes(svg))
    val root = requireNotNull(dom.root) { "the brand SVG has no root element" }
    val intrinsic = root.width.value
    val surface = Surface.makeRasterN32Premul(size, size)
    surface.canvas.scale(size / intrinsic, size / intrinsic)
    dom.setContainerSize(intrinsic, intrinsic)
    dom.render(surface.canvas)
    val data = requireNotNull(surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)) { "PNG encoding failed" }
    return data.bytes
}

/** A PNG-compressed .ico (Windows Vista and later read PNG entries at every size). */
private fun encodeIco(images: List<Pair<Int, ByteArray>>): ByteArray {
    val directory = ByteBuffer.allocate(ICO_HEADER_BYTES + ICO_ENTRY_BYTES * images.size).order(ByteOrder.LITTLE_ENDIAN)
    directory.putShort(0).putShort(1).putShort(images.size.toShort())
    var offset = directory.capacity()
    images.forEach { (size, png) ->
        // 0 stands for 256 in the one-byte width and height fields.
        val dimension = if (size >= ICO_MAX_DIRECT_SIZE) 0 else size
        directory.put(dimension.toByte()).put(dimension.toByte()).put(0).put(0)
        directory.putShort(1).putShort(ICO_BITS_PER_PIXEL.toShort())
        directory.putInt(png.size).putInt(offset)
        offset += png.size
    }
    val out = ByteArrayOutputStream()
    out.write(directory.array())
    images.forEach { (_, png) -> out.write(png) }
    return out.toByteArray()
}

/** An .icns of PNG entries: `icns` + total length, then OSType + entry length + data per entry. */
private fun encodeIcns(entries: List<Pair<String, ByteArray>>): ByteArray {
    val body = ByteArrayOutputStream()
    DataOutputStream(body).use { data ->
        entries.forEach { (type, png) ->
            data.writeBytes(type)
            data.writeInt(ICNS_HEADER_BYTES + png.size)
            data.write(png)
        }
    }
    val out = ByteArrayOutputStream()
    DataOutputStream(out).use { data ->
        data.writeBytes("icns")
        data.writeInt(ICNS_HEADER_BYTES + body.size())
        data.write(body.toByteArray())
    }
    return out.toByteArray()
}
