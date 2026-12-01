package com.keylerperales07.projectmountains.resimdos.runtime.asm

/**
 * Qué hace el bucle de ejecución después de una instrucción.
 *
 * [NEEDS_KEY] y [IDLE] suspenden el programa para que la consola pueda
 * recibir teclas, pero se diferencian en dónde se sigue al reanudar:
 * con NEEDS_KEY la instrucción no pudo completarse y se REPITE entera;
 * con IDLE ya se completó (era una consulta como "¿hay tecla?") y se
 * sigue con la siguiente.
 */
internal enum class Flow { CONTINUE, TERMINATE, NEEDS_KEY, IDLE }

/**
 * Ejecuta una [Instruction] sobre la [Machine]. Aquí vive lo que cada
 * instrucción HACE (mover datos, sumar, desplazar, decidir un salto) y
 * cómo deja las banderas; el estado en sí está en Machine y las
 * interrupciones en [InterruptHandler].
 *
 * Los operandos llegan ya validados por la [OpcodeTable] (combinación
 * permitida, ancho conocido, inmediato dentro de rango), así que aquí
 * no se vuelven a comprobar.
 */
internal class InstructionExecutor(
    private val machine: Machine,
    private val interrupts: InterruptHandler
) {

    /**
     * Vueltas de REP ejecutadas desde la última consulta. Un solo REP MOVSB con
     * CX = 65535 hace 65535 copias dentro de UNA instrucción; el bucle de
     * [AsmProgram] las suma a su cuenta de pasos para que el tope contra
     * programas colgados siga midiendo trabajo real y no instrucciones.
     */
    private var extraWork = 0L

    fun takeExtraWork(): Long {
        val work = extraWork
        extraWork = 0
        return work
    }

    fun execute(instruction: Instruction): Flow {
        val operands = instruction.operands
        val width = instruction.width

        // Por defecto se sigue con la casilla siguiente; los saltos lo sobrescriben abajo.
        machine.ip = instruction.nextAddress

        when (instruction.op) {
            Op.NOP -> Unit

            Op.MOV -> write(operands[0], width, read(operands[1], width))
            Op.XCHG -> {
                val first = read(operands[0], width)
                val second = read(operands[1], width)
                write(operands[0], width, second)
                write(operands[1], width, first)
            }
            Op.LEA -> write(operands[0], 16, effectiveOffset(operands[1] as Operand.Memory))

            Op.ADD -> write(operands[0], width, add(read(operands[0], width), read(operands[1], width), width))
            Op.SUB -> write(operands[0], width, subtract(read(operands[0], width), read(operands[1], width), width))
            Op.CMP -> subtract(read(operands[0], width), read(operands[1], width), width)
            Op.INC -> step(operands[0], width, increase = true)
            Op.DEC -> step(operands[0], width, increase = false)

            Op.AND, Op.OR, Op.XOR ->
                write(operands[0], width, logic(instruction.op, read(operands[0], width), read(operands[1], width), width))
            Op.TEST -> logic(Op.TEST, read(operands[0], width), read(operands[1], width), width)
            // NOT es la única instrucción lógica que no toca ninguna bandera.
            Op.NOT -> write(operands[0], width, read(operands[0], width).inv() and maskOf(width))

            Op.SHL, Op.SHR, Op.SAR, Op.ROL, Op.ROR, Op.RCL, Op.RCR -> shiftOrRotate(instruction)

            Op.MOVS, Op.CMPS, Op.SCAS, Op.LODS, Op.STOS -> runString(instruction)
            Op.CLD -> machine.setFlag(Machine.DF, false)
            Op.STD -> machine.setFlag(Machine.DF, true)

            Op.PUSH -> pushOperand(operands[0])
            Op.POP -> write(operands[0], 16, pop())
            Op.PUSHF -> push((machine.flags and Machine.FLAG_MASK) or FLAGS_ALWAYS_SET)
            Op.POPF -> machine.flags = pop() and Machine.FLAG_MASK

            Op.JMP -> machine.ip = branchTarget(operands[0])
            Op.JCC -> {
                val condition = checkNotNull(instruction.condition) { "JCC sin condición" }
                if (conditionHolds(condition)) machine.ip = branchTarget(operands[0])
            }
            Op.CALL -> {
                // El destino se lee antes de apilar: un CALL indirecto podría depender de la pila.
                val target = branchTarget(operands[0])
                push(instruction.nextAddress)
                machine.ip = target
            }
            Op.RET -> {
                machine.ip = pop()
                // RET n descarta además n bytes de parámetros que el llamador dejó apilados.
                val discard = (operands.firstOrNull() as Operand.Immediate?)?.value ?: 0
                machine.writeRegister(RegisterName.SP, machine.readRegister(RegisterName.SP) + discard)
            }

            Op.INT -> {
                val number = (operands[0] as Operand.Immediate).value
                val flow = interrupts.handle(number, instruction.line)
                // Sin tecla no hay resultado que guardar: al reanudar se vuelve a ejecutar este mismo INT.
                if (flow == Flow.NEEDS_KEY) machine.ip = instruction.address
                return flow
            }
        }
        return Flow.CONTINUE
    }

    /** Destino de un salto o llamada: la etiqueta, o la dirección que guarda el registro o la palabra de memoria. */
    private fun branchTarget(operand: Operand): Int =
        if (operand is Operand.Immediate) operand.value and 0xFFFF else read(operand, 16) and 0xFFFF

    // ---------------------------------------------------------------- acceso a operandos

    private fun read(operand: Operand, width: Int): Int = when (operand) {
        is Operand.Register -> machine.readRegister(operand.register)
        is Operand.Immediate -> operand.value and maskOf(width)
        is Operand.Memory -> {
            val segment = machine.readRegister(operand.segment)
            val offset = effectiveOffset(operand)
            if (width == 8) machine.readByte(segment, offset) else machine.readWord(segment, offset)
        }
    }

    private fun write(operand: Operand, width: Int, value: Int) {
        when (operand) {
            is Operand.Register -> machine.writeRegister(operand.register, value)
            is Operand.Memory -> {
                val segment = machine.readRegister(operand.segment)
                val offset = effectiveOffset(operand)
                if (width == 8) machine.writeByte(segment, offset, value) else machine.writeWord(segment, offset, value)
            }
            is Operand.Immediate -> throw IllegalStateException("Destino inmediato: el parser debió rechazarlo")
        }
    }

    private fun effectiveOffset(operand: Operand.Memory): Int {
        val base = operand.base
        return if (base != null) machine.readRegister(base) else operand.offset
    }

    // ---------------------------------------------------------------- pila

    /**
     * PUSH baja SP y DESPUÉS lee el operando. El orden importa solo en
     * PUSH SP: el 8086 apila el valor ya decrementado (los procesadores
     * posteriores apilan el original), y los programas de la época que
     * dependían de eso siguen funcionando igual aquí.
     */
    private fun pushOperand(operand: Operand) {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(machine.readRegister(RegisterName.SS), sp, read(operand, 16))
    }

    private fun push(value: Int) {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(machine.readRegister(RegisterName.SS), sp, value)
    }

    private fun pop(): Int {
        val sp = machine.readRegister(RegisterName.SP)
        val value = machine.readWord(machine.readRegister(RegisterName.SS), sp)
        machine.writeRegister(RegisterName.SP, (sp + 2) and 0xFFFF)
        return value
    }

    // ---------------------------------------------------------------- aritmética y banderas

    private fun maskOf(width: Int): Int = if (width == 8) 0xFF else 0xFFFF

    private fun signBitOf(width: Int): Int = if (width == 8) 0x80 else 0x8000

    private fun add(a: Int, b: Int, width: Int): Int {
        val full = a + b
        val result = full and maskOf(width)
        machine.setFlag(Machine.CF, full > maskOf(width))
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)
        // Desbordamiento con signo: los dos sumandos tienen el mismo signo y el resultado el contrario.
        machine.setFlag(Machine.OF, ((a xor result) and (b xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    private fun subtract(a: Int, b: Int, width: Int): Int {
        val result = (a - b) and maskOf(width)
        // En una resta CF es el "préstamo": ocurre cuando el sustraendo es mayor que el minuendo sin signo.
        machine.setFlag(Machine.CF, a < b)
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)
        // Desbordamiento con signo: los operandos tienen signo distinto y el resultado cambia el del minuendo.
        machine.setFlag(Machine.OF, ((a xor b) and (a xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    /** ZF, SF y PF dependen solo del resultado; PF mira únicamente el byte bajo, aunque la operación sea de 16 bits. */
    private fun setResultFlags(result: Int, width: Int) {
        machine.setFlag(Machine.ZF, result == 0)
        machine.setFlag(Machine.SF, (result and signBitOf(width)) != 0)
        machine.setFlag(Machine.PF, Integer.bitCount(result and 0xFF) % 2 == 0)
    }

    /** INC y DEC actualizan todas las banderas menos CF, que conservan tal como estaba. */
    private fun step(operand: Operand, width: Int, increase: Boolean) {
        val carryBefore = machine.flag(Machine.CF)
        val current = read(operand, width)
        val result = if (increase) add(current, 1, width) else subtract(current, 1, width)
        machine.setFlag(Machine.CF, carryBefore)
        write(operand, width, result)
    }

    /**
     * AND, OR, XOR y TEST (que es un AND que no guarda el resultado).
     * Las cuatro apagan CF y OF; AF queda indefinido en el 8086 y aquí se apaga.
     */
    private fun logic(op: Op, a: Int, b: Int, width: Int): Int {
        val result = when (op) {
            Op.AND, Op.TEST -> a and b
            Op.OR -> a or b
            else -> a xor b
        }
        machine.setFlag(Machine.CF, false)
        machine.setFlag(Machine.OF, false)
        machine.setFlag(Machine.AF, false)
        setResultFlags(result, width)
        return result
    }

    // ---------------------------------------------------------------- cadenas

    /**
     * Sin prefijo hace una sola vuelta. Con prefijo repite mientras CX no
     * sea cero, descontando 1 de CX por vuelta; CMPS y SCAS además se
     * detienen en cuanto ZF contradice al prefijo (REPE sigue mientras
     * sean iguales, REPNE mientras sean distintos). Con CX = 0 al empezar
     * no se hace ni una vuelta, y las banderas quedan como estaban.
     */
    private fun runString(instruction: Instruction) {
        val op = instruction.op
        val width = instruction.width
        val repeat = instruction.repeat

        if (repeat == RepeatPrefix.NONE) {
            stringStep(op, width)
            return
        }

        val comparing = op == Op.CMPS || op == Op.SCAS
        while (machine.readRegister(RegisterName.CX) != 0) {
            stringStep(op, width)
            extraWork++
            moveIndex(RegisterName.CX, -1)

            if (comparing) {
                val equal = machine.flag(Machine.ZF)
                if (repeat == RepeatPrefix.WHILE_EQUAL && !equal) break
                if (repeat == RepeatPrefix.WHILE_NOT_EQUAL && equal) break
            }
        }
    }

    /**
     * Una vuelta de la instrucción de cadena. El origen es siempre DS:SI y el
     * destino siempre ES:DI (el 8086 no permite cambiar el destino). DF decide
     * si los índices suben (CLD) o bajan (STD) al terminar la vuelta.
     */
    private fun stringStep(op: Op, width: Int) {
        val unit = if (width == 8) 1 else 2
        val delta = if (machine.flag(Machine.DF)) -unit else unit
        val dataSegment = machine.readRegister(RegisterName.DS)
        val extraSegment = machine.readRegister(RegisterName.ES)
        val source = machine.readRegister(RegisterName.SI)
        val destination = machine.readRegister(RegisterName.DI)
        val accumulator = if (width == 8) RegisterName.AL else RegisterName.AX

        when (op) {
            Op.MOVS -> {
                storeMemory(extraSegment, destination, width, loadMemory(dataSegment, source, width))
                moveIndex(RegisterName.SI, delta)
                moveIndex(RegisterName.DI, delta)
            }
            Op.CMPS -> {
                // Compara origen - destino, igual que CMP [SI], [DI] si existiera esa forma.
                subtract(loadMemory(dataSegment, source, width), loadMemory(extraSegment, destination, width), width)
                moveIndex(RegisterName.SI, delta)
                moveIndex(RegisterName.DI, delta)
            }
            Op.SCAS -> {
                subtract(machine.readRegister(accumulator), loadMemory(extraSegment, destination, width), width)
                moveIndex(RegisterName.DI, delta)
            }
            Op.LODS -> {
                machine.writeRegister(accumulator, loadMemory(dataSegment, source, width))
                moveIndex(RegisterName.SI, delta)
            }
            Op.STOS -> {
                storeMemory(extraSegment, destination, width, machine.readRegister(accumulator))
                moveIndex(RegisterName.DI, delta)
            }
            else -> throw IllegalStateException("No es una instrucción de cadena: $op")
        }
    }

    private fun loadMemory(segment: Int, offset: Int, width: Int): Int =
        if (width == 8) machine.readByte(segment, offset) else machine.readWord(segment, offset)

    private fun storeMemory(segment: Int, offset: Int, width: Int, value: Int) {
        if (width == 8) machine.writeByte(segment, offset, value) else machine.writeWord(segment, offset, value)
    }

    /** Suma [delta] (puede ser negativo) a un registro de 16 bits; writeRegister recorta a 16 bits, así que SI = 0 con delta -1 da FFFFh. */
    private fun moveIndex(register: RegisterName, delta: Int) {
        machine.writeRegister(register, machine.readRegister(register) + delta)
    }

    // ---------------------------------------------------------------- desplazamientos y rotaciones

    /**
     * El contador es 1 o CL, y se respeta tal cual (el 8086 no lo recorta
     * a 5 bits como los procesadores posteriores): SHL AX, CL con
     * CL = 20 desplaza veinte veces y deja AX en cero. Con contador 0 no
     * pasa nada, ni siquiera cambian las banderas. Se aplica de a un bit
     * por vuelta, que es exactamente cómo el microcódigo lo hace.
     */
    private fun shiftOrRotate(instruction: Instruction) {
        val target = instruction.operands[0]
        val width = instruction.width
        val countOperand = instruction.operands[1]
        val count = if (countOperand is Operand.Register) machine.readRegister(RegisterName.CL) else 1
        if (count == 0) return

        var value = read(target, width)
        repeat(count) { value = shiftOnce(instruction.op, value, width) }
        write(target, width, value)
    }

    private fun shiftOnce(op: Op, value: Int, width: Int): Int {
        val mask = maskOf(width)
        val sign = signBitOf(width)
        val carryIn = if (machine.flag(Machine.CF)) 1 else 0

        val result: Int
        val carryOut: Boolean
        val overflow: Boolean

        when (op) {
            Op.SHL -> {
                carryOut = (value and sign) != 0
                result = (value shl 1) and mask
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.SHR -> {
                carryOut = (value and 1) != 0
                result = value ushr 1
                overflow = (value and sign) != 0
            }
            Op.SAR -> {
                // El bit de signo se copia hacia la derecha: el número conserva su signo.
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (value and sign)
                overflow = false
            }
            Op.ROL -> {
                carryOut = (value and sign) != 0
                result = ((value shl 1) and mask) or (if (carryOut) 1 else 0)
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.ROR -> {
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (if (carryOut) sign else 0)
                // OF = los dos bits más altos del resultado difieren.
                overflow = ((result and sign) != 0) != ((result and (sign shr 1)) != 0)
            }
            Op.RCL -> {
                // La rotación "con acarreo" trata a CF como un bit más del número.
                carryOut = (value and sign) != 0
                result = ((value shl 1) and mask) or carryIn
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.RCR -> {
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (carryIn * sign)
                overflow = ((value and sign) != 0) != (carryIn == 1)
            }
            else -> throw IllegalStateException("Operación sin desplazamiento: $op")
        }

        machine.setFlag(Machine.CF, carryOut)
        machine.setFlag(Machine.OF, overflow)
        // Los desplazamientos reflejan el resultado en ZF, SF y PF; las rotaciones no las tocan.
        if (op == Op.SHL || op == Op.SHR || op == Op.SAR) setResultFlags(result, width)
        return result
    }

    private fun conditionHolds(condition: Condition): Boolean {
        val carry = machine.flag(Machine.CF)
        val zero = machine.flag(Machine.ZF)
        val sign = machine.flag(Machine.SF)
        val overflow = machine.flag(Machine.OF)
        val parity = machine.flag(Machine.PF)

        return when (condition) {
            Condition.O -> overflow
            Condition.NO -> !overflow
            Condition.B -> carry
            Condition.AE -> !carry
            Condition.E -> zero
            Condition.NE -> !zero
            Condition.BE -> carry || zero
            Condition.A -> !carry && !zero
            Condition.S -> sign
            Condition.NS -> !sign
            Condition.P -> parity
            Condition.NP -> !parity
            Condition.L -> sign != overflow
            Condition.GE -> sign == overflow
            Condition.LE -> zero || sign != overflow
            Condition.G -> !zero && sign == overflow
        }
    }

    private companion object {
        /** En la palabra de banderas que PUSHF apila, el 8086 deja siempre en 1 el bit 1 y los bits 12 a 15. */
        const val FLAGS_ALWAYS_SET = 0xF002
    }
}
