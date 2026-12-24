package com.laddu100.raghavanime

// runs the two tiny functions the embed page ships: _s stores a seed in a
// global, _r mixes three buffers byte by byte, _c xors the two 32 byte
// halves from the data section into the playlist key
object FlixWasm {

    private class Ins(val op: Int, val a: Int = 0)

    private class Func(val locals: Int, val code: List<Ins>, val match: IntArray)

    private class Label(val pc: Int, val end: Int, val loop: Boolean, val sp: Int)

    private class Module(val funcs: List<Func>, val exports: Map<String, Int>, val mem: ByteArray)

    private fun uleb(data: ByteArray, pos: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            val b = data[pos[0]].toInt() and 0xff
            pos[0]++
            result = result or ((b and 0x7f) shl shift)
            shift += 7
            if (b and 0x80 == 0) return result
        }
    }

    private fun sleb(data: ByteArray, pos: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            val b = data[pos[0]].toInt() and 0xff
            pos[0]++
            result = result or ((b and 0x7f) shl shift)
            shift += 7
            if (b and 0x80 == 0) {
                if (b and 0x40 != 0 && shift < 32) result = result or (-1 shl shift)
                return result
            }
        }
    }

    private fun parse(data: ByteArray): Module? {
        if (data.size < 8) return null
        val pos = intArrayOf(8)
        var funcs: List<Func>? = null
        val exports = mutableMapOf<String, Int>()
        val mem = ByteArray(1 shl 20)
        try {
            while (pos[0] < data.size) {
                val section = data[pos[0]].toInt() and 0xff
                pos[0]++
                val size = uleb(data, pos)
                val end = pos[0] + size
                when (section) {
                    7 -> {
                        val count = uleb(data, pos)
                        repeat(count) {
                            val len = uleb(data, pos)
                            val name = String(data, pos[0], len, Charsets.UTF_8)
                            pos[0] += len
                            val kind = data[pos[0]].toInt() and 0xff
                            pos[0]++
                            val index = uleb(data, pos)
                            if (kind == 0) exports[name] = index
                        }
                    }
                    10 -> {
                        val count = uleb(data, pos)
                        val out = mutableListOf<Func>()
                        repeat(count) {
                            val bodySize = uleb(data, pos)
                            val bodyEnd = pos[0] + bodySize
                            var localCount = 0
                            val groups = uleb(data, pos)
                            repeat(groups) {
                                localCount += uleb(data, pos)
                                pos[0]++
                            }
                            val code = mutableListOf<Ins>()
                            while (pos[0] < bodyEnd) {
                                val op = data[pos[0]].toInt() and 0xff
                                pos[0]++
                                when (op) {
                                    0x02, 0x03, 0x04 -> {
                                        sleb(data, pos)
                                        code.add(Ins(op))
                                    }
                                    0x0c, 0x0d, 0x10, 0x20, 0x21, 0x22, 0x23, 0x24 -> {
                                        code.add(Ins(op, uleb(data, pos)))
                                    }
                                    0x41, 0x42 -> code.add(Ins(op, sleb(data, pos)))
                                    0x28, 0x29, 0x2a, 0x2b, 0x2c, 0x2d, 0x2e, 0x2f,
                                    0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
                                    0x38, 0x39, 0x3a, 0x3b, 0x3c, 0x3d, 0x3e -> {
                                        uleb(data, pos)
                                        code.add(Ins(op, uleb(data, pos)))
                                    }
                                    else -> code.add(Ins(op))
                                }
                            }
                            val match = IntArray(code.size) { -1 }
                            val open = mutableListOf<Int>()
                            code.forEachIndexed { idx, ins ->
                                when (ins.op) {
                                    0x02, 0x03, 0x04 -> open.add(idx)
                                    0x0b -> if (open.isNotEmpty()) {
                                        val start = open.removeAt(open.size - 1)
                                        match[start] = idx
                                        match[idx] = start
                                    }
                                }
                            }
                            out.add(Func(localCount, code, match))
                        }
                        funcs = out
                    }
                    11 -> {
                        val count = uleb(data, pos)
                        repeat(count) {
                            val flag = uleb(data, pos)
                            if (flag != 0) return null
                            if (data[pos[0]].toInt() and 0xff != 0x41) return null
                            pos[0]++
                            val offset = sleb(data, pos)
                            if (data[pos[0]].toInt() and 0xff != 0x0b) return null
                            pos[0]++
                            val len = uleb(data, pos)
                            if (offset < 0 || offset + len > mem.size) return null
                            System.arraycopy(data, pos[0], mem, offset, len)
                            pos[0] += len
                        }
                    }
                }
                pos[0] = end
            }
        } catch (_: Exception) {
            return null
        }
        val list = funcs ?: return null
        return Module(list, exports, mem)
    }

    private class Vm(val mod: Module) {
        var global = 0
    }

    private fun run(vm: Vm, funcIndex: Int, params: IntArray): Int? {
        val func = vm.mod.funcs.getOrNull(funcIndex) ?: return null
        val locals = IntArray(params.size + func.locals)
        params.copyInto(locals)
        val stack = IntArray(1024)
        var sp = 0
        val labels = mutableListOf<Label>()
        val code = func.code
        var pc = 0
        var steps = 0
        fun push(v: Int) {
            if (sp == stack.size) return
            stack[sp++] = v
        }
        fun pop(): Int = stack[--sp]
        while (pc < code.size) {
            if (++steps > 4_000_000) return null
            val ins = code[pc]
            when (ins.op) {
                0x02 -> {
                    labels.add(Label(pc + 1, func.match[pc], false, sp))
                    pc++
                }
                0x03 -> {
                    labels.add(Label(pc + 1, func.match[pc], true, sp))
                    pc++
                }
                0x04 -> {
                    val cond = pop()
                    labels.add(Label(pc + 1, func.match[pc], false, sp))
                    pc = if (cond != 0) pc + 1 else func.match[pc] + 1
                }
                0x05 -> {
                    val start = func.match[pc]
                    pc = (if (start >= 0) start else pc) + 1
                }
                0x0b -> {
                    if (labels.isNotEmpty() && labels[labels.size - 1].end == pc) {
                        labels.removeAt(labels.size - 1)
                        pc++
                    } else {
                        return if (sp > 0) stack[sp - 1] else 0
                    }
                }
                0x0c, 0x0d -> {
                    val take = ins.op == 0x0c || pop() != 0
                    if (!take) {
                        pc++
                    } else {
                        val depth = ins.a
                        if (depth >= labels.size) return null
                        val target = labels[labels.size - 1 - depth]
                        sp = target.sp
                        if (target.loop) {
                            val keep = labels.size - depth
                            while (labels.size > keep) labels.removeAt(labels.size - 1)
                            pc = target.pc
                        } else {
                            val keep = labels.size - 1 - depth
                            while (labels.size > keep) labels.removeAt(labels.size - 1)
                            pc = target.end + 1
                        }
                    }
                }
                0x10 -> return null
                0x1a -> {
                    sp--
                    pc++
                }
                0x20 -> {
                    push(locals[ins.a])
                    pc++
                }
                0x21 -> {
                    locals[ins.a] = pop()
                    pc++
                }
                0x22 -> {
                    locals[ins.a] = stack[sp - 1]
                    pc++
                }
                0x23 -> {
                    push(vm.global)
                    pc++
                }
                0x24 -> {
                    vm.global = pop()
                    pc++
                }
                0x2d -> {
                    val addr = pop() + ins.a
                    if (addr < 0 || addr >= vm.mod.mem.size) return null
                    push(vm.mod.mem[addr].toInt() and 0xff)
                    pc++
                }
                0x3a -> {
                    val value = pop()
                    val addr = pop() + ins.a
                    if (addr < 0 || addr >= vm.mod.mem.size) return null
                    vm.mod.mem[addr] = value.toByte()
                    pc++
                }
                0x41, 0x42 -> {
                    push(ins.a)
                    pc++
                }
                0x45 -> {
                    push(if (pop() == 0) 1 else 0)
                    pc++
                }
                0x46 -> {
                    val b = pop(); val a = pop()
                    push(if (a == b) 1 else 0)
                    pc++
                }
                0x47 -> {
                    val b = pop(); val a = pop()
                    push(if (a != b) 1 else 0)
                    pc++
                }
                0x48 -> {
                    val b = pop(); val a = pop()
                    push(if (a < b) 1 else 0)
                    pc++
                }
                0x49 -> {
                    val b = pop(); val a = pop()
                    push(if (a.toUInt() < b.toUInt()) 1 else 0)
                    pc++
                }
                0x4a -> {
                    val b = pop(); val a = pop()
                    push(if (a > b) 1 else 0)
                    pc++
                }
                0x4b -> {
                    val b = pop(); val a = pop()
                    push(if (a.toUInt() > b.toUInt()) 1 else 0)
                    pc++
                }
                0x4c -> {
                    val b = pop(); val a = pop()
                    push(if (a <= b) 1 else 0)
                    pc++
                }
                0x4d -> {
                    val b = pop(); val a = pop()
                    push(if (a.toUInt() <= b.toUInt()) 1 else 0)
                    pc++
                }
                0x4e -> {
                    val b = pop(); val a = pop()
                    push(if (a >= b) 1 else 0)
                    pc++
                }
                0x4f -> {
                    val b = pop(); val a = pop()
                    push(if (a.toUInt() >= b.toUInt()) 1 else 0)
                    pc++
                }
                0x6a -> {
                    val b = pop(); val a = pop()
                    push(a + b)
                    pc++
                }
                0x6b -> {
                    val b = pop(); val a = pop()
                    push(a - b)
                    pc++
                }
                0x6c -> {
                    val b = pop(); val a = pop()
                    push(a * b)
                    pc++
                }
                0x6d -> {
                    val b = pop(); val a = pop()
                    if (b == 0) return null
                    push(a / b)
                    pc++
                }
                0x6e -> {
                    val b = pop(); val a = pop()
                    if (b == 0) return null
                    push((a.toUInt() / b.toUInt()).toInt())
                    pc++
                }
                0x6f -> {
                    val b = pop(); val a = pop()
                    if (b == 0) return null
                    push(a % b)
                    pc++
                }
                0x70 -> {
                    val b = pop(); val a = pop()
                    if (b == 0) return null
                    push((a.toUInt() % b.toUInt()).toInt())
                    pc++
                }
                0x71 -> {
                    val b = pop(); val a = pop()
                    push(a and b)
                    pc++
                }
                0x72 -> {
                    val b = pop(); val a = pop()
                    push(a or b)
                    pc++
                }
                0x73 -> {
                    val b = pop(); val a = pop()
                    push(a xor b)
                    pc++
                }
                0x74 -> {
                    val b = pop(); val a = pop()
                    push(a shl (b and 31))
                    pc++
                }
                0x75 -> {
                    val b = pop(); val a = pop()
                    push(a shr (b and 31))
                    pc++
                }
                0x76 -> {
                    val b = pop(); val a = pop()
                    push(a.toUInt().shr(b and 31).toInt())
                    pc++
                }
                0x77 -> {
                    val b = pop(); val a = pop()
                    push(a.rotateLeft(b and 31))
                    pc++
                }
                0x78 -> {
                    val b = pop(); val a = pop()
                    push(a.rotateRight(b and 31))
                    pc++
                }
                else -> return null
            }
        }
        return if (sp > 0) stack[sp - 1] else 0
    }

    fun xorKey(wasm: ByteArray): ByteArray? {
        val mod = parse(wasm) ?: return null
        val vm = Vm(mod)
        val index = mod.exports["_c"] ?: return null
        val ptr = run(vm, index, IntArray(0)) ?: return null
        if (ptr < 0 || ptr + 32 > mod.mem.size) return null
        return mod.mem.copyOfRange(ptr, ptr + 32)
    }

    fun mix(wasm: ByteArray, seed: Int, a: ByteArray, b: ByteArray, c: ByteArray): ByteArray? {
        val mod = parse(wasm) ?: return null
        val vm = Vm(mod)
        val seedFunc = mod.exports["_s"]
        if (seedFunc != null) {
            run(vm, seedFunc, intArrayOf(seed)) ?: return null
        } else {
            vm.global = seed
        }
        val mixFunc = mod.exports["_r"] ?: return null
        val size = a.size
        val h = 1000
        val l = h + size
        val cc = l + size
        val t = cc + size
        if (t + size > mod.mem.size) return null
        System.arraycopy(a, 0, mod.mem, h, size)
        System.arraycopy(b, 0, mod.mem, l, minOf(b.size, size))
        System.arraycopy(c, 0, mod.mem, cc, minOf(c.size, size))
        run(vm, mixFunc, intArrayOf(h, l, cc, t, size)) ?: return null
        return mod.mem.copyOfRange(t, t + size)
    }
}
