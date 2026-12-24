package ru.gureev

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window

internal object FileDialogPicker {
    private interface Dialogs : StdCallLibrary {
        fun GetOpenFileNameW(parameters: OpenFileName): Boolean
    }

    @Structure.FieldOrder(
        "length", "owner", "instance", "filter", "customFilter", "customFilterLength", "filterIndex",
        "file", "fileLength", "fileTitle", "fileTitleLength", "initialDirectory", "title", "flags",
        "fileOffset", "fileExtension", "defaultExtension", "customData", "hook", "template", "reserved",
        "reservedFlags", "extendedFlags",
    )
    class OpenFileName : Structure() {
        @JvmField var length = 0
        @JvmField var owner: Pointer? = null
        @JvmField var instance: Pointer? = null
        @JvmField var filter: Pointer? = null
        @JvmField var customFilter: Pointer? = null
        @JvmField var customFilterLength = 0
        @JvmField var filterIndex = 1
        @JvmField var file: Pointer? = null
        @JvmField var fileLength = 0
        @JvmField var fileTitle: Pointer? = null
        @JvmField var fileTitleLength = 0
        @JvmField var initialDirectory: WString? = null
        @JvmField var title: WString? = null
        @JvmField var flags = 0
        @JvmField var fileOffset: Short = 0
        @JvmField var fileExtension: Short = 0
        @JvmField var defaultExtension: WString? = null
        @JvmField var customData: Pointer? = null
        @JvmField var hook: Pointer? = null
        @JvmField var template: WString? = null
        @JvmField var reserved: Pointer? = null
        @JvmField var reservedFlags = 0
        @JvmField var extendedFlags = 0
    }

    private val dialogs by lazy { Native.load("comdlg32", Dialogs::class.java) }

    fun open(owner: Window, title: String, extension: String): String? {
        val mask = "Файлы $extension (*.$extension)\u0000*.$extension\u0000\u0000".toByteArray(Charsets.UTF_16LE)
        Memory(mask.size.toLong()).use { filter ->
            filter.write(0, mask, 0, mask.size)
            Memory(65_536).use { filename ->
                filename.clear()
                val options = OpenFileName().apply {
                    length = size()
                    this.owner = Native.getWindowPointer(owner)
                    this.filter = filter
                    file = filename
                    fileLength = 32_768
                    this.title = WString(title)
                    defaultExtension = WString(extension)
                    flags = 0x80000 or 0x1000 or 0x800 or 0x8 // Explorer, existing file and path, preserve CWD.
                }
                return if (dialogs.GetOpenFileNameW(options)) {
                    filename.getWideString(0).takeIf { it.endsWith(".$extension", ignoreCase = true) }
                } else null
            }
        }
    }
}
