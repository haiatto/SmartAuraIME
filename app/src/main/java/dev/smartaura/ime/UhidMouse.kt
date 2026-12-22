package dev.smartaura.ime

import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * /dev/uhid で「本物のUSBマウス」と同じ扱いになる仮想マウスを作る。
 * Android XR のマウスカーソルは実際の入力機器にしか反応しないため。
 * /dev/uhid は uhid グループ（adb の shell ユーザーなど）しか開けないので、
 * これは shell 権限（adb や Shizuku）で動かす。
 */
class UhidMouse(name: String = "Smart Aura Phone Mouse") : AutoCloseable {
    private val out = FileOutputStream("/dev/uhid")

    init {
        val b = event(UHID_CREATE2)
        b.position(4)
        b.put(name.toByteArray().copyOf(128))      // name
        b.position(4 + 256)
        b.putShort(DESCRIPTOR.size.toShort())      // rd_size
        b.putShort(0x03)                           // bus: USB
        b.putInt(0x1d6b)                           // vendor
        b.putInt(0x5a01)                           // product
        b.putInt(1)                                // version
        b.putInt(0)                                // country
        b.put(DESCRIPTOR)
        write(b)
    }

    /** dx, dy, wheel は -127..127。buttons: bit0=左 bit1=右 bit2=中 */
    fun report(buttons: Int, dx: Int, dy: Int, wheel: Int = 0) {
        val b = event(UHID_INPUT2)
        b.position(4)
        b.putShort(4)
        b.put(buttons.toByte()); b.put(clamp(dx)); b.put(clamp(dy)); b.put(clamp(wheel))
        write(b)
    }

    /** 大きな移動は分割して送る */
    fun move(dx: Int, dy: Int, buttons: Int = 0) {
        var rx = dx; var ry = dy
        do {
            val sx = rx.coerceIn(-127, 127); val sy = ry.coerceIn(-127, 127)
            report(buttons, sx, sy)
            rx -= sx; ry -= sy
        } while (rx != 0 || ry != 0)
    }

    override fun close() {
        runCatching { write(event(UHID_DESTROY)) }
        out.close()
    }

    private fun clamp(v: Int) = v.coerceIn(-127, 127).toByte()
    private fun event(type: Int) = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply { putInt(type) }
    private fun write(b: ByteBuffer) { out.write(b.array()); out.flush() }

    companion object {
        private const val UHID_DESTROY = 1
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val EVENT_SIZE = 4380

        // 3ボタン + X/Y/ホイール（相対・8bit）の一般的なマウス
        private val DESCRIPTOR = byteArrayOf(
            0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01, 0x09, 0x01, 0xA1.toByte(), 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95.toByte(), 0x03, 0x75, 0x01, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x03, 0x81.toByte(), 0x06,
            0xC0.toByte(), 0xC0.toByte(),
        )

        /** 試験用: adb shell から app_process で起動して左右に動かす */
        @JvmStatic
        fun main(args: Array<String>) {
            UhidMouse().use { m ->
                Thread.sleep(1500)
                repeat(4) {
                    repeat(40) { m.move(8, 0); Thread.sleep(16) }
                    repeat(40) { m.move(-8, 0); Thread.sleep(16) }
                }
                repeat(20) { m.move(0, 6); Thread.sleep(16) }
                Thread.sleep(3000)
            }
            println("done")
        }
    }
}
