package com.laddu100.raghavanime

import java.util.HashMap

class FlixWasm(module: ByteArray) {

    private class Func(val type: Int, val extraLocals: Int, val body: ByteArray) {
        val endOf = HashMap<Int, Int>()
        val elseOf = HashMap<Int, Int>()
    }

    private class Block(val kind: Int, val start: Int, val arity: Int, val height: Int)

    private val memory: ByteArray
    private val globals: LongArray
    private val funcs: MutableList<Func?> = ArrayList()
    private val exports = HashMap<String, Int>()
    private val types = ArrayList<Pair<IntArray, IntArray>>()

    init {
        require(module.size > 8 && module[0].toInt() == 0 && module[1] == 'a'.code.toByte() &&
            module[2] == 's'.code.toByte() && module[3] == 'm'.code.toByte()) { "not wasm" }
        var pages = 1
        var globalValues = LongArray(0)
        val dataSegments = ArrayList<Pair<Int, ByteArray>>()
        var p = 8
        while (p < module.size) {
            val id = module[p++].toInt() and 0xFF
            val size = uleb(module, p).also { p = it.second }.first
            val end = p + size
            when (id) {
                1 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) {
                        p++ // 0x60
                        val np = uleb(module, p).also { p = it.second }.first
                        val params = IntArray(np) { module[p++].toInt() and 0xFF }
                        val nr = uleb(module, p).also { p = it.second }.first
                        val results = IntArray(nr) { module[p++].toInt() and 0xFF }
                        types.add(params to results)
                    }
                }
                3 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) {
                        val t = uleb(module, p).also { p = it.second }.first
                        funcs.add(Func(t, 0, ByteArray(0)))
                    }
                }
                5 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) {
                        val flags = module[p++].toInt() and 0xFF
                        pages = uleb(module, p).also { p = it.second }.first
                        if (flags == 1) p = uleb(module, p).second
                    }
                }
                6 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    globalValues = LongArray(n)
                    repeat(n) { i ->
                        p++ // valtype
                        p++ // mutability
                        val op = module[p].toInt() and 0xFF
                        val v = sleb(module, p + 1)
                        globalValues[i] = when (op) {
                            0x41 -> v.first and 0xFFFFFFFFL
                            0x42 -> v.first
                            else -> 0L
                        }
                        p = v.second
                        p++ // end
                    }
                }
                7 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) {
                        val len = uleb(module, p).also { p = it.second }.first
                        val name = String(module, p, len, Charsets.UTF_8)
                        p += len
                        val kind = module[p++].toInt() and 0xFF
                        val index = uleb(module, p).also { p = it.second }.first
                        if (kind == 0) exports[name] = index
                    }
                }
                10 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) { i ->
                        val size2 = uleb(module, p).also { p = it.second }.first
                        val fend = p + size2
                        val nl = uleb(module, p).also { p = it.second }.first
                        var extra = 0
                        repeat(nl) {
                            val count = uleb(module, p).also { p = it.second }.first
                            p++ // valtype
                            extra += count
                        }
                        val body = module.copyOfRange(p, fend)
                        val type = funcs.getOrNull(i)?.type ?: 0
                        val func = Func(type, extra, body)
                        funcs[i] = func
                        scan(func)
                        p = fend
                    }
                }
                11 -> {
                    val n = uleb(module, p).also { p = it.second }.first
                    repeat(n) {
                        val flags = uleb(module, p).also { p = it.second }.first
                        if (flags == 2) p = uleb(module, p).second
                        if (flags == 1) {
                            val len = uleb(module, p).also { p = it.second }.first
                            p += len
                        } else {
                            val offset = sleb(module, p + 1).first.toInt()
                            p = sleb(module, p + 1).second
                            p++ // end
                            val len = uleb(module, p).also { p = it.second }.first
                            dataSegments.add(offset to module.copyOfRange(p, p + len))
                            p += len
                        }
                    }
                }
                else -> {}
            }
            p = end
        }
        memory = ByteArray(pages * 65536)
        globals = globalValues
        for ((offset, bytes) in dataSegments) {
            val len = minOf(bytes.size.toLong(), memory.size.toLong() - offset).toInt()
            if (len > 0) System.arraycopy(bytes, 0, memory, offset, len)
        }
    }

    private fun scan(f: Func) {
        val body = f.body
        val stack = ArrayList<Int>()
        var p = 0
        while (p < body.size) {
            val start = p
            val op = body[p].toInt() and 0xFF
            p = decode(body, p)
            when (op) {
                0x02, 0x03, 0x04 -> stack.add(start)
                0x05 -> if (stack.isNotEmpty()) f.elseOf[stack.last()] = p
                0x0B -> if (stack.isNotEmpty()) f.endOf[stack.removeAt(stack.size - 1)] = p
            }
        }
    }

    private fun uleb(m: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var p = start
        while (true) {
            val b = m[p++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return result to p
    }

    private fun sleb(m: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var p = start
        var b = 0
        do {
            b = m[p++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            shift += 7
        } while (b and 0x80 != 0)
        if (shift < 64 && b and 0x40 != 0) result = result or (-1L shl shift)
        return result to p
    }

    private fun decode(m: ByteArray, start: Int): Int {
        val op = m[start].toInt() and 0xFF
        var p = start + 1
        when (op) {
            0x02, 0x03, 0x04 -> p = sleb(m, p).second
            0x0C, 0x0D, 0x10, 0x20, 0x21, 0x22, 0x23, 0x24, 0x41, 0x42 -> p = sleb(m, p).second
            0x0E -> {
                val n = uleb(m, p).also { p = it.second }.first
                repeat(n + 1) { p = uleb(m, p).second }
            }
            0x11 -> {
                p = uleb(m, p).second
                p = uleb(m, p).second
            }
            0x1C -> {
                val n = uleb(m, p).also { p = it.second }.first
                p += n
            }
            in 0x28..0x3E -> {
                p = uleb(m, p).second
                p = uleb(m, p).second
            }
            0x43 -> p += 4
            0x44 -> p += 8
            0x40 -> p = uleb(m, p).second
        }
        return p
    }

    fun write(address: Int, data: ByteArray) {
        val len = minOf(data.size.toLong(), memory.size.toLong() - address).toInt()
        if (len > 0) System.arraycopy(data, 0, memory, address, len)
    }

    fun read(address: Int, length: Int): ByteArray {
        val len = minOf(length.toLong(), memory.size.toLong() - address).toInt()
        return if (len <= 0) ByteArray(0) else memory.copyOfRange(address, address + len)
    }

    fun call(name: String, vararg args: Long): Long? {
        val f = funcs.getOrNull(exports[name] ?: return null) ?: return null
        val signature = types.getOrNull(f.type)
        val locals = LongArray((signature?.first?.size ?: 0) + f.extraLocals)
        System.arraycopy(args, 0, locals, 0, minOf(args.size, locals.size))
        return exec(f, locals)
    }

    private fun blockArity(bt: Long, kind: Int): Int {
        if (bt >= 0) {
            val t = types.getOrNull(bt.toInt()) ?: return 0
            return if (kind == 0x03) t.first.size else t.second.size
        }
        return if (bt == -1L || bt == -2L) 1 else 0
    }

    private fun exec(f: Func, locals: LongArray): Long? {
        val code = f.body
        val resultCount = types.getOrNull(f.type)?.second?.size ?: 0
        val stack = LongArray(1024)
        val blocks = arrayOfNulls<Block>(128)
        var sp = 0
        var depth = 0
        var pc = 0

        fun load(addr: Int, len: Int): Long {
            if (addr < 0 || addr + len > memory.size) throw IllegalStateException("oob")
            var v = 0L
            for (i in 0 until len) v = v or ((memory[addr + i].toLong() and 0xFF) shl (8 * i))
            return v
        }

        fun store(addr: Int, v: Long, len: Int) {
            if (addr < 0 || addr + len > memory.size) throw IllegalStateException("oob")
            for (i in 0 until len) memory[addr + i] = ((v ushr (8 * i)) and 0xFF).toByte()
        }

        fun memOffset(): Int {
            val align = uleb(code, pc + 1)
            val offset = uleb(code, align.second)
            pc = offset.second
            return offset.first
        }

        fun address(offset: Int): Int = ((stack[--sp] and 0xFFFFFFFFL).toInt() + offset).also {
            if (it < 0) throw IllegalStateException("oob")
        }

        fun branch(n: Int) {
            val target = depth - 1 - n
            if (target < 0) throw IllegalStateException("br")
            val block = blocks[target] ?: throw IllegalStateException("br")
            val arity = block.arity
            for (i in 0 until arity) stack[block.height + i] = stack[sp - arity + i]
            sp = block.height + arity
            pc = if (block.kind == 0x03) sleb(code, block.start + 1).second else f.endOf[block.start] ?: throw IllegalStateException("br")
            depth = target + 1
        }

        try {
            while (pc < code.size) {
                val op = code[pc].toInt() and 0xFF
                when (op) {
                    0x00 -> throw IllegalStateException("unreachable")
                    0x01 -> pc++
                    0x02, 0x03 -> {
                        val bt = sleb(code, pc + 1)
                        blocks[depth] = Block(op, pc, blockArity(bt.first, op), sp - if (op == 0x03) blockArity(bt.first, 0x03) else 0)
                        depth++
                        pc = bt.second
                    }
                    0x04 -> {
                        val bt = sleb(code, pc + 1)
                        val cond = stack[--sp]
                        blocks[depth] = Block(op, pc, blockArity(bt.first, op), sp)
                        depth++
                        pc = if (cond and 0xFFFFFFFFL != 0L) bt.second else f.elseOf[pc] ?: f.endOf[pc] ?: throw IllegalStateException("if")
                    }
                    0x05 -> {
                        val block = blocks[depth - 1] ?: throw IllegalStateException("else")
                        pc = f.endOf[block.start] ?: throw IllegalStateException("else")
                    }
                    0x0B -> {
                        depth--
                        pc++
                        if (depth < 0) break
                    }
                    0x0C -> {
                        val n = sleb(code, pc + 1).first.toInt()
                        branch(n)
                    }
                    0x0D -> {
                        val n = sleb(code, pc + 1)
                        val cond = stack[--sp]
                        if (cond and 0xFFFFFFFFL != 0L) branch(n.first.toInt()) else pc = n.second
                    }
                    0x0E -> {
                        var q = uleb(code, pc + 1).second
                        val count = uleb(code, pc + 1).first
                        val targets = IntArray(count)
                        for (i in 0 until count) {
                            val t = uleb(code, q)
                            targets[i] = t.first
                            q = t.second
                        }
                        val def = uleb(code, q)
                        val index = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        branch(targets.getOrNull(index) ?: def.first)
                    }
                    0x0F -> return if (resultCount > 0) stack[sp - resultCount] else 0L
                    0x10 -> {
                        val idx = sleb(code, pc + 1).first.toInt()
                        val callee = funcs.getOrNull(idx) ?: return null
                        val signature = types.getOrNull(callee.type)
                        val nparams = signature?.first?.size ?: 0
                        val callArgs = LongArray(nparams)
                        for (i in 0 until nparams) callArgs[i] = stack[sp - nparams + i]
                        sp -= nparams
                        val r = exec(callee, callArgs)
                        if ((signature?.second?.size ?: 0) > 0) stack[sp++] = r ?: 0L
                        pc = sleb(code, pc + 1).second
                    }
                    0x1A -> {
                        sp--
                        pc++
                    }
                    0x1B, 0x1C -> {
                        val c = stack[--sp]
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = if (c and 0xFFFFFFFFL != 0L) a else b
                        pc = if (op == 0x1B) pc + 1 else {
                            val n = uleb(code, pc + 1)
                            n.second + n.first
                        }
                    }
                    0x20 -> {
                        val i = sleb(code, pc + 1)
                        stack[sp++] = locals.getOrNull(i.first.toInt()) ?: 0L
                        pc = i.second
                    }
                    0x21 -> {
                        val i = sleb(code, pc + 1).first.toInt()
                        val v = stack[--sp]
                        if (i in locals.indices) locals[i] = v
                        pc = sleb(code, pc + 1).second
                    }
                    0x22 -> {
                        val i = sleb(code, pc + 1).first.toInt()
                        if (i in locals.indices) locals[i] = stack[sp - 1]
                        pc = sleb(code, pc + 1).second
                    }
                    0x23 -> {
                        val i = sleb(code, pc + 1)
                        stack[sp++] = globals.getOrNull(i.first.toInt()) ?: 0L
                        pc = i.second
                    }
                    0x24 -> {
                        val i = sleb(code, pc + 1)
                        val idx = i.first.toInt()
                        if (idx in globals.indices) globals[idx] = stack[--sp] else sp--
                        pc = i.second
                    }
                    0x28 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 4) and 0xFFFFFFFFL
                    }
                    0x29 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 8)
                    }
                    0x2C -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 1).toByte().toLong()
                    }
                    0x2D -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 1) and 0xFF
                    }
                    0x2E -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 2).toShort().toLong()
                    }
                    0x2F -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 2) and 0xFFFF
                    }
                    0x30 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 1).toByte().toLong()
                    }
                    0x31 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 1) and 0xFF
                    }
                    0x32 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 2).toShort().toLong()
                    }
                    0x33 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 2) and 0xFFFF
                    }
                    0x34 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 4).toInt().toLong()
                    }
                    0x35 -> {
                        val a = address(memOffset())
                        stack[sp++] = load(a, 4) and 0xFFFFFFFFL
                    }
                    0x36 -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 4)
                    }
                    0x37 -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 8)
                    }
                    0x3A -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 1)
                    }
                    0x3B -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 2)
                    }
                    0x3C -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 1)
                    }
                    0x3D -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 2)
                    }
                    0x3E -> {
                        val v = stack[--sp]
                        store(address(memOffset()), v, 4)
                    }
                    0x3F -> {
                        stack[sp++] = (memory.size / 65536).toLong()
                        pc++
                    }
                    0x40 -> {
                        sp--
                        stack[sp++] = (memory.size / 65536).toLong()
                        pc = uleb(code, pc + 1).second
                    }
                    0x41 -> {
                        val v = sleb(code, pc + 1)
                        stack[sp++] = v.first and 0xFFFFFFFFL
                        pc = v.second
                    }
                    0x42 -> {
                        val v = sleb(code, pc + 1)
                        stack[sp++] = v.first
                        pc = v.second
                    }
                    0x45 -> {
                        stack[sp - 1] = if (stack[sp - 1] and 0xFFFFFFFFL == 0L) 1L else 0L
                        pc++
                    }
                    0x46, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x4D, 0x4E, 0x4F -> {
                        val b = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val a = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val r = when (op) {
                            0x46 -> a == b
                            0x47 -> a != b
                            0x48 -> a < b
                            0x49 -> unsignedCompare(a, b) < 0
                            0x4A -> a > b
                            0x4B -> unsignedCompare(a, b) > 0
                            0x4C -> a <= b
                            0x4D -> unsignedCompare(a, b) <= 0
                            0x4E -> a >= b
                            else -> unsignedCompare(a, b) >= 0
                        }
                        stack[sp++] = if (r) 1L else 0L
                        pc++
                    }
                    0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        val r = when (op) {
                            0x50 -> a == 0L
                            0x51 -> a == b
                            0x52 -> a != b
                            0x53 -> a < b
                            0x54 -> unsignedCompare(a, b) < 0
                            0x55 -> a > b
                            0x56 -> unsignedCompare(a, b) > 0
                            0x57 -> a <= b
                            0x58 -> unsignedCompare(a, b) <= 0
                            0x59 -> a >= b
                            else -> unsignedCompare(a, b) >= 0
                        }
                        stack[sp++] = if (r) 1L else 0L
                        pc++
                    }
                    0x67, 0x68, 0x69 -> {
                        val a = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        stack[sp++] = when (op) {
                            0x67 -> Integer.numberOfLeadingZeros(a).toLong()
                            0x68 -> Integer.numberOfTrailingZeros(a).toLong()
                            else -> Integer.bitCount(a).toLong()
                        }
                        pc++
                    }
                    0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x6F, 0x70, 0x71, 0x72, 0x73, 0x74, 0x75, 0x76 -> {
                        val b = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val a = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val r = when (op) {
                            0x6A -> a + b
                            0x6B -> a - b
                            0x6C -> a * b
                            0x6D -> if (b == 0) 0 else a / b
                            0x6E -> if (b == 0) 0 else unsignedDiv(a, b)
                            0x6F -> if (b == 0) 0 else a % b
                            0x70 -> if (b == 0) 0 else unsignedRem(a, b)
                            0x71 -> a and b
                            0x72 -> a or b
                            0x73 -> a xor b
                            0x74 -> a shl (b and 31)
                            0x75 -> a shr (b and 31)
                            else -> a ushr (b and 31)
                        }
                        stack[sp++] = (r.toLong() and 0xFFFFFFFFL)
                        pc++
                    }
                    0x77 -> {
                        val b = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val a = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        stack[sp++] = (Integer.rotateLeft(a, b and 31).toLong() and 0xFFFFFFFFL)
                        pc++
                    }
                    0x78 -> {
                        val b = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        val a = (stack[--sp] and 0xFFFFFFFFL).toInt()
                        stack[sp++] = (Integer.rotateRight(a, b and 31).toLong() and 0xFFFFFFFFL)
                        pc++
                    }
                    0x79, 0x7A, 0x7B -> {
                        val a = stack[--sp]
                        stack[sp++] = when (op) {
                            0x79 -> java.lang.Long.numberOfLeadingZeros(a).toLong()
                            0x7A -> java.lang.Long.numberOfTrailingZeros(a).toLong()
                            else -> java.lang.Long.bitCount(a).toLong()
                        }
                        pc++
                    }
                    0x7C, 0x7D, 0x7E, 0x7F, 0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = when (op) {
                            0x7C -> a + b
                            0x7D -> a - b
                            0x7E -> a * b
                            0x7F -> if (b == 0L) 0L else a / b
                            0x80 -> if (b == 0L) 0L else unsignedDiv(a, b)
                            0x81 -> a and b
                            0x82 -> a or b
                            0x83 -> a xor b
                            0x84 -> a shl (b and 63).toInt()
                            0x85 -> a shr (b and 63).toInt()
                            else -> a ushr (b and 63).toInt()
                        }
                        pc++
                    }
                    0xA7 -> {
                        stack[sp - 1] = stack[sp - 1] and 0xFFFFFFFFL
                        pc++
                    }
                    0xAC -> pc++
                    0xAD -> {
                        stack[sp - 1] = stack[sp - 1] and 0xFFFFFFFFL
                        pc++
                    }
                    else -> return null
                }
            }
            return if (resultCount > 0) stack[sp - resultCount] else 0L
        } catch (_: Exception) {
            if (resultCount == 0) return 0L
            return null
        }
    }

    private fun unsignedCompare(a: Int, b: Int): Int =
        unsignedCompare(a.toLong() and 0xFFFFFFFFL, b.toLong() and 0xFFFFFFFFL)

    private fun unsignedDiv(a: Int, b: Int): Int =
        ((a.toLong() and 0xFFFFFFFFL) / (b.toLong() and 0xFFFFFFFFL)).toInt()

    private fun unsignedRem(a: Int, b: Int): Int =
        ((a.toLong() and 0xFFFFFFFFL) % (b.toLong() and 0xFFFFFFFFL)).toInt()

    private fun unsignedCompare(a: Long, b: Long): Int {
        if (a == b) return 0
        val aNegative = a < 0L
        return if (aNegative == (b < 0L)) (if (a < b) -1 else 1) else if (aNegative) 1 else -1
    }

    private fun unsignedDiv(a: Long, b: Long): Long {
        val mask = java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE)
        val dividend = java.math.BigInteger.valueOf(a).and(mask)
        val divisor = java.math.BigInteger.valueOf(b).and(mask)
        return dividend.divide(divisor).toLong()
    }
}
