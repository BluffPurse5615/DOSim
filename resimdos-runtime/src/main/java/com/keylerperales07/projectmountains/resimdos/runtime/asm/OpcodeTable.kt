package com.keylerperales07.projectmountains.resimdos.runtime.asm

/**
 * Las formas de operandos que distingue el 8086. Cada mnemónico de la
 * [OpcodeTable] pertenece a una; las instrucciones de una misma forma
 * aceptan exactamente las mismas combinaciones.
 */
internal enum class OperandForm {
    /** Sin operandos: NOP, PUSHF, POPF, CLD, STD y las instrucciones de cadena (MOVSB, CMPSW...). */
    NONE,

    /** Destino (registro o memoria) y fuente (registro, memoria o inmediato): MOV, ADD, SUB, CMP, AND, OR, XOR, TEST. */
    TWO_WAY,

    /** Dos operandos que se intercambian, sin inmediatos: XCHG. */
    EXCHANGE,

    /** Un solo operando, registro o memoria: INC, DEC, NOT. */
    ONE_RM,

    /** Destino y un contador que en el 8086 solo puede ser 1 o CL: SHL, SHR, SAR, ROL, ROR, RCL, RCR. */
    SHIFT,

    /** Un registro de 16 bits o una palabra de memoria: PUSH, POP. */
    STACK_WORD,

    /** Registro de 16 bits y una dirección de memoria: LEA. */
    LOAD_ADDRESS,

    /** Salto condicional: solo una etiqueta. */
    JUMP_LABEL,

    /** JMP y CALL: una etiqueta, o un registro/palabra de memoria con la dirección (salto indirecto). */
    BRANCH,

    /** RET, con un número opcional de bytes que se descartan de la pila. */
    RETURN,

    /** INT número. */
    INTERRUPT
}

/**
 * [width] es el ancho fijo que ya dice el propio mnemónico (MOVSB = 8,
 * MOVSW = 16); 0 si el ancho sale de los operandos. [acceptsRepeat] marca
 * las instrucciones de cadena, las únicas que admiten REP delante.
 */
internal class OpcodeEntry(
    val mnemonic: String,
    val op: Op,
    val form: OperandForm,
    val condition: Condition? = null,
    val width: Int = 0,
    val acceptsRepeat: Boolean = false
)

/**
 * La tabla única de instrucciones: de ella leen el parser (para saber si
 * una palabra es una instrucción y qué operandos admite) y, más
 * adelante, el ensamblador a bytes y el decodificador de binarios.
 *
 * Por ahora cada fila dice mnemónico, instrucción y forma de operandos.
 * La tercera columna prevista en la especificación (los bytes de cada
 * codificación) se agrega con el ensamblador a bytes: hasta que exista
 * quien los lea, las tablas de ModRM que necesitan no sirven de nada.
 * Mientras tanto cada instrucción ocupa una casilla fija
 * ([INSTRUCTION_SLOT_BYTES]).
 */
internal object OpcodeTable {

    private val byMnemonic: Map<String, OpcodeEntry>

    init {
        val rows = mutableListOf<OpcodeEntry>()

        fun row(mnemonic: String, op: Op, form: OperandForm) {
            rows += OpcodeEntry(mnemonic, op, form)
        }

        fun stringRow(mnemonic: String, op: Op, width: Int) {
            rows += OpcodeEntry(mnemonic, op, OperandForm.NONE, width = width, acceptsRepeat = true)
        }

        fun jump(condition: Condition, vararg mnemonics: String) {
            for (mnemonic in mnemonics) rows += OpcodeEntry(mnemonic, Op.JCC, OperandForm.JUMP_LABEL, condition)
        }

        row("NOP", Op.NOP, OperandForm.NONE)
        row("PUSHF", Op.PUSHF, OperandForm.NONE)
        row("POPF", Op.POPF, OperandForm.NONE)
        row("CLD", Op.CLD, OperandForm.NONE)
        row("STD", Op.STD, OperandForm.NONE)

        stringRow("MOVSB", Op.MOVS, 8)
        stringRow("MOVSW", Op.MOVS, 16)
        stringRow("CMPSB", Op.CMPS, 8)
        stringRow("CMPSW", Op.CMPS, 16)
        stringRow("SCASB", Op.SCAS, 8)
        stringRow("SCASW", Op.SCAS, 16)
        stringRow("LODSB", Op.LODS, 8)
        stringRow("LODSW", Op.LODS, 16)
        stringRow("STOSB", Op.STOS, 8)
        stringRow("STOSW", Op.STOS, 16)

        row("MOV", Op.MOV, OperandForm.TWO_WAY)
        row("ADD", Op.ADD, OperandForm.TWO_WAY)
        row("SUB", Op.SUB, OperandForm.TWO_WAY)
        row("CMP", Op.CMP, OperandForm.TWO_WAY)
        row("AND", Op.AND, OperandForm.TWO_WAY)
        row("OR", Op.OR, OperandForm.TWO_WAY)
        row("XOR", Op.XOR, OperandForm.TWO_WAY)
        row("TEST", Op.TEST, OperandForm.TWO_WAY)

        row("XCHG", Op.XCHG, OperandForm.EXCHANGE)
        row("LEA", Op.LEA, OperandForm.LOAD_ADDRESS)

        row("INC", Op.INC, OperandForm.ONE_RM)
        row("DEC", Op.DEC, OperandForm.ONE_RM)
        row("NOT", Op.NOT, OperandForm.ONE_RM)

        row("SHL", Op.SHL, OperandForm.SHIFT)
        row("SAL", Op.SHL, OperandForm.SHIFT)
        row("SHR", Op.SHR, OperandForm.SHIFT)
        row("SAR", Op.SAR, OperandForm.SHIFT)
        row("ROL", Op.ROL, OperandForm.SHIFT)
        row("ROR", Op.ROR, OperandForm.SHIFT)
        row("RCL", Op.RCL, OperandForm.SHIFT)
        row("RCR", Op.RCR, OperandForm.SHIFT)

        row("PUSH", Op.PUSH, OperandForm.STACK_WORD)
        row("POP", Op.POP, OperandForm.STACK_WORD)

        row("JMP", Op.JMP, OperandForm.BRANCH)
        row("CALL", Op.CALL, OperandForm.BRANCH)
        row("RET", Op.RET, OperandForm.RETURN)
        row("INT", Op.INT, OperandForm.INTERRUPT)

        jump(Condition.O, "JO")
        jump(Condition.NO, "JNO")
        jump(Condition.B, "JB", "JNAE", "JC")
        jump(Condition.AE, "JAE", "JNB", "JNC")
        jump(Condition.E, "JE", "JZ")
        jump(Condition.NE, "JNE", "JNZ")
        jump(Condition.BE, "JBE", "JNA")
        jump(Condition.A, "JA", "JNBE")
        jump(Condition.S, "JS")
        jump(Condition.NS, "JNS")
        jump(Condition.P, "JP", "JPE")
        jump(Condition.NP, "JNP", "JPO")
        jump(Condition.L, "JL", "JNGE")
        jump(Condition.GE, "JGE", "JNL")
        jump(Condition.LE, "JLE", "JNG")
        jump(Condition.G, "JG", "JNLE")

        byMnemonic = rows.associateBy { it.mnemonic }
    }

    /** Instrucciones del 8086 que la especificación promete pero los pasos siguientes del roadmap todavía no implementan. */
    private val pending: Set<String> = (
        "LDS LES XLAT LAHF SAHF IN OUT " +
        "ADC SBB NEG MUL IMUL DIV IDIV CBW CWD AAA AAS AAM AAD DAA DAS " +
        "RETF LOOP LOOPE LOOPZ LOOPNE LOOPNZ JCXZ " +
        "INTO IRET HLT WAIT LOCK ESC CLC STC CMC CLI STI"
    ).split(' ').toSet()

    private val repeatPrefixes = mapOf(
        "REP" to RepeatPrefix.WHILE_EQUAL,
        "REPE" to RepeatPrefix.WHILE_EQUAL,
        "REPZ" to RepeatPrefix.WHILE_EQUAL,
        "REPNE" to RepeatPrefix.WHILE_NOT_EQUAL,
        "REPNZ" to RepeatPrefix.WHILE_NOT_EQUAL
    )

    /** Devuelve el prefijo si la palabra es REP, REPE, REPZ, REPNE o REPNZ; null si no. */
    fun repeatPrefix(word: String): RepeatPrefix? = repeatPrefixes[word.uppercase()]

    fun find(mnemonic: String): OpcodeEntry? = byMnemonic[mnemonic.uppercase()]

    fun isPending(word: String): Boolean = word.uppercase() in pending

    /**
     * Comprueba que los operandos sean una combinación que el 8086
     * acepta para esa instrucción y devuelve el ancho de la operación
     * (8 o 16; 0 si la instrucción no opera sobre datos). Falla antes de
     * ejecutar nada, para que un error de sintaxis no deje el programa a
     * medias en pantalla.
     */
    fun checkOperands(entry: OpcodeEntry, operands: List<Operand>, line: Int): Int {
        fun invalid(): Nothing = throw AsmException("Invalid operand", line)

        return when (entry.form) {
            OperandForm.NONE -> {
                if (operands.isNotEmpty()) invalid()
                entry.width
            }

            OperandForm.INTERRUPT -> {
                val number = (operands.singleOrNull() as? Operand.Immediate)?.value ?: invalid()
                if (number !in 0..0xFF) invalid()
                0
            }

            OperandForm.JUMP_LABEL -> {
                val target = (operands.singleOrNull() as? Operand.Immediate)?.value ?: invalid()
                if (target !in 0..0xFFFF) invalid()
                0
            }

            OperandForm.BRANCH -> {
                val target = operands.singleOrNull() ?: invalid()
                when (target) {
                    is Operand.Immediate -> if (target.value !in 0..0xFFFF) invalid()
                    is Operand.Register -> if (target.register.width != 16 || isSegment(target)) invalid()
                    // Un salto indirecto lee una palabra con la dirección; BYTE PTR no tiene sentido.
                    is Operand.Memory -> if (target.width == 8) invalid()
                }
                16
            }

            OperandForm.RETURN -> {
                if (operands.size > 1) invalid()
                val extra = operands.firstOrNull()
                if (extra != null && (extra !is Operand.Immediate || extra.value !in 0..0xFFFF)) invalid()
                0
            }

            OperandForm.ONE_RM -> {
                val target = operands.singleOrNull() ?: invalid()
                if (target is Operand.Immediate || isSegment(target)) invalid()
                widthOf(target) ?: invalid()
            }

            OperandForm.STACK_WORD -> {
                val target = operands.singleOrNull() ?: invalid()
                when (target) {
                    is Operand.Immediate -> invalid()
                    is Operand.Register -> {
                        if (target.register.width != 16) invalid()
                        // POP CS no existe en el 8086 que modelamos: cambiaría de segmento de código a medias.
                        if (entry.op == Op.POP && target.register == RegisterName.CS) invalid()
                    }
                    is Operand.Memory -> if (target.width == 8) invalid()
                }
                16
            }

            OperandForm.LOAD_ADDRESS -> {
                if (operands.size != 2) invalid()
                val dest = operands[0]
                val source = operands[1]
                if (dest !is Operand.Register || dest.register.group != RegisterGroup.GENERAL16) invalid()
                // LEA calcula una dirección, así que la fuente tiene que ser memoria: LEA DX, [valor].
                if (source !is Operand.Memory || source.width == 8) invalid()
                16
            }

            OperandForm.EXCHANGE -> {
                if (operands.size != 2) invalid()
                val first = operands[0]
                val second = operands[1]
                if (first is Operand.Immediate || second is Operand.Immediate) invalid()
                if (first is Operand.Memory && second is Operand.Memory) invalid()
                if (isSegment(first) || isSegment(second)) invalid()
                val firstWidth = widthOf(first)
                val secondWidth = widthOf(second)
                val width = firstWidth ?: secondWidth ?: invalid()
                if (firstWidth != null && secondWidth != null && firstWidth != secondWidth) invalid()
                width
            }

            OperandForm.SHIFT -> {
                if (operands.size != 2) invalid()
                val target = operands[0]
                val count = operands[1]
                if (target is Operand.Immediate || isSegment(target)) invalid()
                val width = widthOf(target) ?: invalid()
                // El 8086 solo desplaza de a 1 bit o tantas veces como diga CL; SHL AX, 4 es del 186.
                val countIsOne = count is Operand.Immediate && count.value == 1
                val countIsCl = count is Operand.Register && count.register == RegisterName.CL
                if (!countIsOne && !countIsCl) invalid()
                width
            }

            OperandForm.TWO_WAY -> {
                if (operands.size != 2) invalid()
                val dest = operands[0]
                val source = operands[1]
                if (dest is Operand.Immediate) invalid()
                if (dest is Operand.Memory && source is Operand.Memory) invalid()

                if (isSegment(dest) || isSegment(source)) {
                    // Solo MOV segmento <-> registro de 16 bits; CS no se puede escribir.
                    if (entry.op != Op.MOV) invalid()
                    if (dest !is Operand.Register || source !is Operand.Register) invalid()
                    if (dest.register.group == RegisterGroup.SEGMENT && source.register.group == RegisterGroup.SEGMENT) invalid()
                    if (dest.register.group == RegisterGroup.GENERAL8 || source.register.group == RegisterGroup.GENERAL8) invalid()
                    if (dest.register == RegisterName.CS) invalid()
                    return 16
                }

                val destWidth = widthOf(dest)
                val sourceWidth = widthOf(source)
                // Memoria con inmediato y sin BYTE/WORD PTR es ambiguo: el 8086 no puede adivinar el tamaño.
                val width = destWidth ?: sourceWidth ?: invalid()
                if (destWidth != null && sourceWidth != null && destWidth != sourceWidth) invalid()

                if (source is Operand.Immediate) {
                    val allowed = if (width == 8) -0x80..0xFF else -0x8000..0xFFFF
                    if (source.value !in allowed) invalid()
                }
                width
            }
        }
    }

    private fun widthOf(operand: Operand): Int? = when (operand) {
        is Operand.Register -> operand.register.width
        is Operand.Memory -> operand.width
        is Operand.Immediate -> null
    }

    private fun isSegment(operand: Operand): Boolean =
        operand is Operand.Register && operand.register.group == RegisterGroup.SEGMENT
}
