/*
 * Copyright 2026 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package com.netflix.gradle.jakartaee

import org.apache.tomcat.jakartaee.bcel.Const
import org.apache.tomcat.jakartaee.bcel.classfile.Attribute
import org.apache.tomcat.jakartaee.bcel.classfile.ConstantPool
import org.apache.tomcat.jakartaee.bcel.classfile.Module
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

internal object ModuleAttributeMigration {
    fun rewrite(module: Module, pool: ConstantPool, canonical: IntArray, packageTargets: Map<Int, List<Int>>): Attribute {
        // Bundled BCEL can parse Module attributes but has no public editing API for their tables.
        // Rebuild only this payload (JVMS 4.7.25), then let BCEL parse and serialize the class.
        val serialized = ByteArrayOutputStream()
        module.dump(DataOutputStream(serialized))
        val input = DataInputStream(serialized.toByteArray().inputStream())
        val nameIndex = input.readUnsignedShort()
        input.readInt()
        val payload = ByteArrayOutputStream()
        val output = DataOutputStream(payload)
        output.writeShort(canonical[input.readUnsignedShort()])
        output.writeShort(input.readUnsignedShort())
        output.writeShort(input.readUnsignedShort())

        val requirements = input.readTable {
            Requirement(canonical[readUnsignedShort()], readUnsignedShort(), readUnsignedShort())
        }.groupBy { it.module }.values.map { entries ->
            val flags = entries.fold(0) { flags, entry -> flags or entry.flags }
            entries.first().copy(flags = if (entries.all { it.flags and Const.ACC_STATIC_PHASE.toInt() != 0 }) {
                flags
            } else {
                flags and Const.ACC_STATIC_PHASE.toInt().inv()
            })
        }
        output.writeTable(requirements) {
            writeShort(it.module)
            writeShort(it.flags)
            writeShort(it.version)
        }
        repeat(2) {
            val directives = input.readTable {
                QualifiedDirective(readUnsignedShort(), readUnsignedShort(),
                    readTable { canonical[readUnsignedShort()] })
            }.flatMap { directive ->
                (packageTargets[directive.packaze] ?: listOf(directive.packaze))
                    .map { directive.copy(packaze = canonical[it]) }
            }.groupBy { it.packaze }.values.map { entries ->
                QualifiedDirective(entries.first().packaze,
                    entries.fold(0) { flags, entry -> flags or entry.flags },
                    if (entries.any { it.targets.isEmpty() }) emptyList() else entries.flatMap { it.targets }.distinct())
            }
            output.writeTable(directives) {
                writeShort(it.packaze)
                writeShort(it.flags)
                writeTable(it.targets) { target -> writeShort(target) }
            }
        }
        output.writeTable(input.readTable { canonical[readUnsignedShort()] }.distinct()) { writeShort(it) }
        val providers = input.readTable {
            Provider(canonical[readUnsignedShort()], readTable { canonical[readUnsignedShort()] })
        }.groupBy { it.service }.values.map { entries ->
            Provider(entries.first().service, entries.flatMap { it.implementations }.distinct())
        }
        output.writeTable(providers) {
            writeShort(it.service)
            writeTable(it.implementations) { implementation -> writeShort(implementation) }
        }
        check(input.available() == 0) { "Unexpected trailing data in Module attribute" }

        val result = ByteArrayOutputStream()
        DataOutputStream(result).apply {
            writeShort(nameIndex)
            writeInt(payload.size())
            payload.writeTo(this)
        }
        return Attribute.readAttribute(DataInputStream(result.toByteArray().inputStream()), pool)
    }

    private fun <T> DataInputStream.readTable(readEntry: DataInputStream.() -> T): List<T> =
        List(readUnsignedShort()) { readEntry() }

    private fun <T> DataOutputStream.writeTable(entries: List<T>, writeEntry: DataOutputStream.(T) -> Unit) {
        writeShort(entries.size)
        entries.forEach { writeEntry(it) }
    }

    private data class Requirement(val module: Int, val flags: Int, val version: Int)
    private data class QualifiedDirective(val packaze: Int, val flags: Int, val targets: List<Int>)
    private data class Provider(val service: Int, val implementations: List<Int>)
}
