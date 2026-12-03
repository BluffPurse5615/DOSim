package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.KeyboardBuffer
import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext
import com.keylerperales07.projectmountains.resimdos.runtime.shell.DosClock
import com.keylerperales07.projectmountains.resimdos.runtime.shell.DosClockFormat
import java.util.Locale

/**
 * Puente entre los bytes que imprime un programa y el canal de salida
 * del runtime, que solo sabe recibir líneas completas
 * ([ProcessContext.writeLine]). Un programa DOS imprime carácter a
 * carácter y marca el fin de línea con CR LF (0Dh 0Ah), así que aquí se
 * va juntando el texto y se entrega una línea cada vez que llega el LF.
 *
 * El CR (retorno de carro) se descarta: sobre una consola de líneas no
 * tiene efecto visible. Los bytes se leen como ISO-8859-1, igual que
 * el parser los escribió, así que lo que va en un DB sale igual en
 * pantalla; la página de códigos 437 llega con el vídeo (Paso 7).
 *
 * Con entrada de teclado hay un detalle más: cuando el programa se
 * detiene a esperar una tecla, lo que ya imprimió sin salto de línea
 * (su "prompt") se entrega aparte y la línea queda ABIERTA: el usuario
 * escribe justo después, y esa línea ya está en pantalla. El primer LF
 * que imprima el programa después de leer solo cierra esa línea, sin
 * dejar una línea en blanco de más.
 */
internal class ConsoleOutput(private val context: ProcessContext) {

    private val pending = StringBuilder()
    private var lineOpen = false

    fun write(code: Int) {
        when (code) {
            0x0A -> endLine()
            0x0D -> Unit
            else -> pending.append((code and 0xFF).toChar())
        }
    }

    /** Entrega lo que quede sin terminar (un programa que imprime "Hola$" sin CR LF) al acabar la ejecución. */
    fun finish() {
        if (pending.isNotEmpty()) endLine()
    }

    /** El programa va a esperar una tecla: lo escrito hasta ahora sin LF pasa a ser el prompt que ve el usuario. */
    fun suspendForInput() {
        context.offerPrompt(pending.toString())
        pending.setLength(0)
        lineOpen = true
    }

    private fun endLine() {
        if (lineOpen) {
            lineOpen = false
            // La línea que el usuario acaba de teclear ya está en pantalla: este LF solo la cierra.
            if (pending.isEmpty()) return
        }
        context.writeLine(pending.toString())
        pending.setLength(0)
    }
}

/**
 * Atiende INT 20h, INT 21h, INT 25h, INT 26h e INT 27h. De INT 21h:
 * terminar, pantalla, teclado (01h, 06h, 07h, 08h, 0Ah, 0Bh, 0Ch),
 * archivos con FCB (0Fh a 17h, 21h a 24h, 27h a 29h, que resuelve
 * [FcbService]), disco (0Dh, 0Eh, 19h, 1Ah, 1Bh, 1Ch) y fecha y hora
 * (2Ah a 2Eh, sobre el [DosClock] de la sesión).
 *
 * Sobre el "eco": la consola es un cuadro de texto editable y lo que el
 * usuario teclea ya queda a la vista mientras escribe. Por eso 01h NO
 * vuelve a imprimir la tecla, y 07h/08h (que no deben mostrarla) no
 * pueden ocultarla todavía; eso queda para la pantalla de celdas del
 * Paso 7, donde las teclas llegan una a una.
 */
internal class InterruptHandler(
    private val machine: Machine,
    private val console: ConsoleOutput,
    private val keyboard: KeyboardBuffer,
    private val files: FcbService,
    private val clock: DosClock
) {

    /** Función 2Eh: DOS 1.x solo la guarda; no hay lecturas de verificación que hacer sobre una carpeta. */
    private var verifyWrites = false

    fun handle(number: Int, line: Int): Flow = when (number) {
        0x20 -> Flow.TERMINATE
        0x21 -> dosFunction(line)
        0x25, 0x26 -> absoluteDiskAccess()
        // "Terminar y quedar residente": no hay otros programas que vayan a correr después,
        // así que no queda nada que conservar en memoria; acaba igual que INT 20h.
        0x27 -> Flow.TERMINATE
        else -> throw AsmException("Unsupported interrupt ${hex(number)}", line)
    }

    private fun dosFunction(line: Int): Flow {
        val function = machine.readRegister(RegisterName.AH)
        return when (function) {
            0x00 -> Flow.TERMINATE
            0x01, 0x07, 0x08 -> readKey()
            0x02 -> {
                console.write(machine.readRegister(RegisterName.DL))
                Flow.CONTINUE
            }
            0x06 -> directConsole()
            0x09 -> {
                printDollarString(line)
                Flow.CONTINUE
            }
            0x0A -> readBufferedLine()
            0x0B -> inputStatus()
            0x0C -> flushThenRead(line)

            0x0D -> {
                files.flushAll()
                Flow.CONTINUE
            }
            0x0E -> {
                // Hay una sola unidad montada: elegir otra no cambia nada. AL dice cuántas existen.
                machine.writeRegister(RegisterName.AL, 1)
                Flow.CONTINUE
            }
            0x0F -> withFcb(files::open)
            0x10 -> withFcb(files::close)
            0x11 -> withFcb(files::searchFirst)
            0x12 -> withFcb(files::searchNext)
            0x13 -> withFcb(files::delete)
            0x14 -> withFcb(files::readSequential)
            0x15 -> withFcb(files::writeSequential)
            0x16 -> withFcb(files::create)
            0x17 -> withFcb(files::rename)
            0x19 -> {
                machine.writeRegister(RegisterName.AL, files.currentDriveIndex())
                Flow.CONTINUE
            }
            0x1A -> {
                files.setDta(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
                Flow.CONTINUE
            }
            0x1B -> {
                files.allocationInfo(0)
                Flow.CONTINUE
            }
            0x1C -> {
                files.allocationInfo(machine.readRegister(RegisterName.DL))
                Flow.CONTINUE
            }
            0x21 -> withFcb(files::randomRead)
            0x22 -> withFcb(files::randomWrite)
            0x23 -> withFcb(files::fileSizeInRecords)
            0x24 -> {
                files.setRandomFromPosition(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
                Flow.CONTINUE
            }
            0x27 -> blockTransfer(write = false)
            0x28 -> blockTransfer(write = true)
            0x29 -> parseFilename()

            0x2A -> getDate()
            0x2B -> setDate()
            0x2C -> getTime()
            0x2D -> setTime()
            0x2E -> {
                verifyWrites = machine.readRegister(RegisterName.AL) != 0
                Flow.CONTINUE
            }
            else -> throw AsmException("Unsupported DOS function ${hex(function)}", line)
        }
    }

    /** Las funciones de archivo reciben el FCB en DS:DX y devuelven su resultado en AL. */
    private fun withFcb(action: (segment: Int, offset: Int) -> Int): Flow {
        val code = action(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
        machine.writeRegister(RegisterName.AL, code)
        return Flow.CONTINUE
    }

    /** 27h y 28h: CX trae cuántos registros y vuelve con cuántos se procesaron. */
    private fun blockTransfer(write: Boolean): Flow {
        val segment = machine.readRegister(RegisterName.DS)
        val offset = machine.readRegister(RegisterName.DX)
        val count = machine.readRegister(RegisterName.CX)

        val result = if (write) files.randomBlockWrite(segment, offset, count) else files.randomBlockRead(segment, offset, count)
        machine.writeRegister(RegisterName.CX, result.records)
        machine.writeRegister(RegisterName.AL, result.code)
        return Flow.CONTINUE
    }

    /** 29h: texto en DS:SI, FCB en ES:DI, bits de control en AL. SI queda justo después del nombre leído. */
    private fun parseFilename(): Flow {
        val textOffset = machine.readRegister(RegisterName.SI)
        val (code, consumed) = files.parseFilename(
            machine.readRegister(RegisterName.DS), textOffset,
            machine.readRegister(RegisterName.ES), machine.readRegister(RegisterName.DI),
            machine.readRegister(RegisterName.AL)
        )
        machine.writeRegister(RegisterName.SI, textOffset + consumed)
        machine.writeRegister(RegisterName.AL, code)
        return Flow.CONTINUE
    }

    /**
     * INT 25h (leer) e INT 26h (escribir) sectores absolutos. ReSim-FS es una
     * carpeta de archivos, no una imagen con sectores, así que no hay nada que
     * leer ni escribir: se responde "falla general" (0Ch) o, si AL no es la
     * unidad montada, "unidad desconocida" (01h). Lo que sí se respeta es el
     * contrato de la interrupción: DOS vuelve con RETF y deja en la pila las
     * banderas de antes de la llamada, que el programa tiene que sacar con POPF.
     */
    private fun absoluteDiskAccess(): Flow {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(
            machine.readRegister(RegisterName.SS), sp,
            (machine.flags and Machine.FLAG_MASK) or FLAGS_ALWAYS_SET
        )

        val unit = machine.readRegister(RegisterName.AL)
        machine.writeRegister(RegisterName.AX, if (unit == files.currentDriveIndex()) 0x0C else 0x01)
        machine.setFlag(Machine.CF, true)
        return Flow.CONTINUE
    }

    /** 2Ah: CX = año, DH = mes, DL = día, AL = día de la semana (0 = domingo). */
    private fun getDate(): Flow {
        val date = clock.currentDate()
        machine.writeRegister(RegisterName.CX, date.year)
        machine.writeRegister(RegisterName.DH, date.month)
        machine.writeRegister(RegisterName.DL, date.day)
        machine.writeRegister(RegisterName.AL, clock.currentDayOfWeek())
        return Flow.CONTINUE
    }

    /** 2Bh: AL = 0 si la fecha era válida y se cambió, FFh si no (año fuera de 1980-2099, 31 de febrero...). */
    private fun setDate(): Flow {
        // La validación es la misma de DATE, así que se le pasa el texto que DATE aceptaría.
        val date = DosClockFormat.parseDate(
            "%d-%d-%d".format(
                Locale.ROOT,
                machine.readRegister(RegisterName.DH),
                machine.readRegister(RegisterName.DL),
                machine.readRegister(RegisterName.CX)
            )
        )
        if (date == null) {
            machine.writeRegister(RegisterName.AL, 0xFF)
        } else {
            clock.setDate(date)
            machine.writeRegister(RegisterName.AL, 0)
        }
        return Flow.CONTINUE
    }

    /** 2Ch: CH = hora, CL = minuto, DH = segundo, DL = centésimas. */
    private fun getTime(): Flow {
        val time = clock.currentTime()
        machine.writeRegister(RegisterName.CH, time.hour)
        machine.writeRegister(RegisterName.CL, time.minute)
        machine.writeRegister(RegisterName.DH, time.second)
        machine.writeRegister(RegisterName.DL, time.centis)
        return Flow.CONTINUE
    }

    /** 2Dh: mismos registros que 2Ch; AL = 0 si la hora era válida, FFh si no. */
    private fun setTime(): Flow {
        val time = DosClockFormat.parseTime(
            "%d:%d:%d.%02d".format(
                Locale.ROOT,
                machine.readRegister(RegisterName.CH),
                machine.readRegister(RegisterName.CL),
                machine.readRegister(RegisterName.DH),
                machine.readRegister(RegisterName.DL)
            )
        )
        if (time == null) {
            machine.writeRegister(RegisterName.AL, 0xFF)
        } else {
            clock.setTime(time)
            machine.writeRegister(RegisterName.AL, 0)
        }
        return Flow.CONTINUE
    }

    /** 01h, 07h y 08h: esperan una tecla y la devuelven en AL. Sin tecla, la instrucción se repetirá al reanudar. */
    private fun readKey(): Flow {
        val key = keyboard.poll() ?: return Flow.NEEDS_KEY
        machine.writeRegister(RegisterName.AL, key)
        return Flow.CONTINUE
    }

    /** 06h: con DL distinto de FFh imprime DL; con FFh consulta el teclado sin esperar (ZF = 1 si no hay tecla). */
    private fun directConsole(): Flow {
        val dl = machine.readRegister(RegisterName.DL)
        if (dl != 0xFF) {
            console.write(dl)
            return Flow.CONTINUE
        }

        val key = keyboard.poll()
        if (key == null) {
            machine.setFlag(Machine.ZF, true)
            machine.writeRegister(RegisterName.AL, 0)
            return Flow.IDLE
        }
        machine.setFlag(Machine.ZF, false)
        machine.writeRegister(RegisterName.AL, key)
        return Flow.CONTINUE
    }

    /**
     * 0Bh: AL = FFh si hay una tecla esperando, 00h si no. Nunca bloquea,
     * pero un programa que la consulta en bucle ("espera una tecla")
     * dejaría la app girando sin dar paso al usuario; por eso, cuando no
     * hay tecla, se cede el control y el programa queda en pausa hasta
     * que el usuario envíe una línea.
     */
    private fun inputStatus(): Flow {
        val available = !keyboard.isEmpty()
        machine.writeRegister(RegisterName.AL, if (available) 0xFF else 0x00)
        return if (available) Flow.CONTINUE else Flow.IDLE
    }

    /**
     * 0Ah: lee una línea completa al búfer de DS:DX. Formato del búfer:
     * byte 0 = tamaño máximo (incluye el CR final), byte 1 = cuántos
     * caracteres se leyeron (lo escribe DOS), y desde el byte 2 los
     * caracteres terminados en CR. Lo que no cabe se descarta.
     */
    private fun readBufferedLine(): Flow {
        val segment = machine.readRegister(RegisterName.DS)
        val base = machine.readRegister(RegisterName.DX)
        val capacity = machine.readByte(segment, base)
        if (capacity == 0) return Flow.CONTINUE
        if (!keyboard.hasCompleteLine()) return Flow.NEEDS_KEY

        var count = 0
        while (true) {
            val key = keyboard.poll() ?: break
            if (key == KeyboardBuffer.ENTER) break
            if (count < capacity - 1) {
                machine.writeByte(segment, base + 2 + count, key)
                count++
            }
        }
        machine.writeByte(segment, base + 1, count)
        machine.writeByte(segment, base + 2 + count, KeyboardBuffer.ENTER)
        return Flow.CONTINUE
    }

    /**
     * 0Ch: vacía el búfer de teclado y ejecuta la función que indica AL
     * (solo 01h, 06h, 07h, 08h o 0Ah; con otra, AL = 0 y no hace nada).
     * Como hace DOS, redirige copiando AL en AH: así, si la función
     * pedida tiene que esperar y la instrucción se repite al reanudar,
     * ya no se ejecuta como 0Ch y no borra la tecla recién llegada.
     */
    private fun flushThenRead(line: Int): Flow {
        keyboard.clear()
        val requested = machine.readRegister(RegisterName.AL)
        if (requested !in KEYBOARD_FUNCTIONS) {
            machine.writeRegister(RegisterName.AL, 0)
            return Flow.CONTINUE
        }
        machine.writeRegister(RegisterName.AH, requested)
        return dosFunction(line)
    }

    /**
     * Función 09h: imprime desde DS:DX hasta el primer '$' (que no se
     * imprime). Si un programa olvida el '$', DOS real seguía
     * imprimiendo memoria sin parar; aquí se corta tras recorrer los 64 KB
     * del segmento para no colgar la consola.
     */
    private fun printDollarString(line: Int) {
        val segment = machine.readRegister(RegisterName.DS)
        var offset = machine.readRegister(RegisterName.DX)

        for (scanned in 0..0xFFFF) {
            val code = machine.readByte(segment, offset)
            if (code == '$'.code) return
            console.write(code)
            offset = (offset + 1) and 0xFFFF
        }
        throw AsmException("Missing \$ terminator", line)
    }

    private fun hex(value: Int): String = "%02X".format(value) + "h"

    private companion object {
        val KEYBOARD_FUNCTIONS = setOf(0x01, 0x06, 0x07, 0x08, 0x0A)

        /** Bits que el 8086 deja siempre en 1 en la palabra de banderas apilada: el 1 y del 12 al 15. */
        const val FLAGS_ALWAYS_SET = 0xF002
    }
}
