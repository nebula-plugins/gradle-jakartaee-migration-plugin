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

import com.netflix.gradle.jakartaee.specifications.Specification
import org.apache.tomcat.jakartaee.ClassConverter
import org.apache.tomcat.jakartaee.EESpecProfiles
import org.apache.tomcat.jakartaee.bcel.classfile.*
import org.apache.tomcat.jakartaee.bcel.classfile.Module as ModuleAttribute
import java.io.ByteArrayOutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

internal class ModuleDescriptorMigration {
    fun rewriteArchive(archive: Path): Boolean {
        val replacements = linkedMapOf<String, ByteArray>()
        ZipFile(archive.toFile()).use { zip ->
            for (entry in zip.entries()) {
                if (entry.name == "module-info.class" || entry.name.matches(MULTI_RELEASE_DESCRIPTOR)) {
                    val original = zip.getInputStream(entry).use { it.readBytes() }
                    val migrated = rewrite(original)
                    if (!original.contentEquals(migrated)) replacements[entry.name] = migrated
                }
            }
        }
        if (replacements.isEmpty()) return false
        FileSystems.newFileSystem(archive, null as ClassLoader?).use { zip ->
            replacements.forEach { (name, bytes) -> Files.write(zip.getPath(name), bytes) }
        }
        return true
    }

    fun rewrite(original: ByteArray): ByteArray {
        val descriptor = ClassParser(original.inputStream(), "module-info.class").parse()
        if (descriptor.attributes.none { it is ModuleAttribute }) return original

        val pool = descriptor.constantPool
        val constants = pool.constantPool.toMutableList()
        val utf8Indices = constants.mapIndexedNotNull { index, constant ->
            (constant as? ConstantUtf8)?.let { it.bytes to index }
        }.toMap().toMutableMap()
        // Map module identities before Tomcat's namespace conversion loses their original spelling.
        constants.filterIsInstance<ConstantModule>().forEach { module ->
            val source = module.getBytes(pool)
            val target = Specification.MODULE_REPLACEMENTS[source] ?: source
            if (source != target) {
                module.nameIndex = utf8Indices.getOrPut(target) {
                    check(constants.size < 65535) { "Module descriptor constant pool is full" }
                    constants.size.also { constants.add(ConstantUtf8(target)) }
                }
            }
        }
        pool.constantPool = constants.toTypedArray()

        val output = ByteArrayOutputStream()
        ClassConverter().convert("module-info.class", descriptor.bytes.inputStream(), output, EESpecProfiles.EE)
        val converted = ClassParser(output.toByteArray().inputStream(), "module-info.class").parse()
        val convertedPool = converted.constantPool
        val indices = mutableMapOf<Pair<Byte, String>, Int>()
        val canonical = IntArray(convertedPool.length) { index ->
            val constant = convertedPool.constantPool[index]
            val name = when (constant) {
                is ConstantModule -> constant.getBytes(convertedPool)
                is ConstantPackage -> constant.getBytes(convertedPool)
                is ConstantClass -> constant.getBytes(convertedPool)
                else -> null
            }
            if (name == null) index else indices.getOrPut(constant.tag to name) { index }
        }
        converted.attributes = converted.attributes.map { attribute ->
            when (attribute) {
                is ModuleAttribute -> ModuleAttributeMigration.rewrite(attribute, convertedPool, canonical)
                is ModulePackages -> {
                    val packages = attribute.packageIndexTable.map { canonical[it] }.distinct().toIntArray()
                    ModulePackages(attribute.nameIndex, 2 + 2 * packages.size, packages, convertedPool)
                }
                else -> attribute
            }
        }.toTypedArray()
        val migrated = converted.bytes
        return if (original.contentEquals(migrated)) original else migrated
    }

    private companion object {
        val MULTI_RELEASE_DESCRIPTOR = Regex("META-INF/versions/[0-9]+/module-info\\.class")
    }
}
