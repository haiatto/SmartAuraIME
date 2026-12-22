package dev.smartaura.ime

import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * /dev/uhid で「本物のUSBキーボード」に見える仮想キーボードを作る（UhidMouse と同じ仕組み）。
 * アプリによっては、物理キーボードがつながっている時だけショートカットのキー表示を出すため、その確認用。
 * shell 権限（Shizuku）で動かす。
 */
class UhidKeyboard(name: String = "Smart Aura Phone Keyboard") : AutoCloseable {
    private val out = FileOutputStream("/dev/uhid")

    init {
        val b = event(UHID_CREATE2)
        b.position(4)
        b.put(name.toByteArray().copyOf(128))
        b.position(4 + 256)
        b.putShort(DESCRIPTOR.size.toShort())
        b.putShort(0x03)        // USB
        b.putInt(0x1d6b)
        b.putInt(0x5a02)
        b.putInt(1)
        b.putInt(0)
        b.put(DESCRIPTOR)
        write(b)
    }

    /** modifiers: bit0=左Ctrl bit1=左Shift bit2=左Alt bit3=左Meta。usage は HID のキー番号（0 = なし） */
    fun report(modifiers: Int, usage: Int) {
        val b = event(UHID_INPUT2)
        b.position(4)
        b.putShort(8)
        b.put(modifiers.toByte()); b.put(0); b.put(usage.toByte()); b.put(0); b.put(0); b.put(0); b.put(0); b.put(0)
        write(b)
    }

    /** 組み合わせキーを押して放す */
    fun tap(modifiers: Int, usage: Int) {
        report(modifiers, 0); Thread.sleep(15)
        report(modifiers, usage); Thread.sleep(40)
        report(modifiers, 0); Thread.sleep(15)
        report(0, 0)
    }

    override fun close() {
        runCatching { write(event(UHID_DESTROY)) }
        out.close()
    }

    private fun event(type: Int) = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply { putInt(type) }
    private fun write(b: ByteBuffer) { out.write(b.array()); out.flush() }

    companion object {
        private const val UHID_DESTROY = 1
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val EVENT_SIZE = 4380

        const val MOD_CTRL = 1; const val MOD_SHIFT = 2; const val MOD_ALT = 4; const val MOD_META = 8
        const val KEY_D = 0x07; const val KEY_R = 0x15; const val KEY_SLASH = 0x38

        // 一般的なブートキーボード（修飾キー8つ + 同時6キー）
        private val DESCRIPTOR = byteArrayOf(
            0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
            0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(), 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
            0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
            0xC0.toByte(),
        )
    }
}
