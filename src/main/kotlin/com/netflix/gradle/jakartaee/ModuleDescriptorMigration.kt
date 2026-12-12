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
import org.apache.tomcat.jakartaee.EESpecProfiles
import org.apache.tomcat.jakartaee.bcel.classfile.*
import org.apache.tomcat.jakartaee.bcel.classfile.Module as ModuleAttribute
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

internal class ModuleDescriptorMigration {
    fun rewriteArchive(archive: Path): Boolean {
        val replacements = linkedMapOf<String, ByteArray>()
        ZipFile(archive.toFile()).use { zip ->
            val packageNames = linkedMapOf<String, MutableSet<String>>()
            if (zip.entries().asSequence().any { it.name == "module-info.class" || it.name.matches(MULTI_RELEASE_DESCRIPTOR) }) {
                // Recover source packages from migrated class names, honoring class-selective rules.
                for (entry in zip.entries()) {
                    if (!entry.isDirectory && entry.name.endsWith(".class") && !entry.name.endsWith("module-info.class")) {
                        val className = entry.name.replace(MULTI_RELEASE_PREFIX, "").removeSuffix(".class")
                        val originalPackage = EESpecProfiles.JEE8.convert(className).substringBeforeLast('/', "")
                        val convertedPackage = className.substringBeforeLast('/', "")
                        if (originalPackage.isNotEmpty()) packageNames.getOrPut(originalPackage) { linkedSetOf() }.add(convertedPackage)
                    }
                }
            }
            for (entry in zip.entries()) {
                if (entry.name == "module-info.class" || entry.name.matches(MULTI_RELEASE_DESCRIPTOR)) {
                    val original = zip.getInputStream(entry).use { it.readBytes() }
                    val migrated = rewrite(original, packageNames)
                    if (!original.contentEquals(migrated)) {
                        replacements[entry.name] = migrated
                    }
                } else if (entry.name.endsWith(".jar") || entry.name.endsWith(".war") || entry.name.endsWith(".zip")) {
                    // Tomcat also migrates nested archives, so their descriptors must follow suit.
                    val nested = Files.createTempFile("jakartaee-module", ".jar")
                    try {
                        zip.getInputStream(entry).use { Files.copy(it, nested, StandardCopyOption.REPLACE_EXISTING) }
                        if (rewriteArchive(nested)) replacements[entry.name] = Files.readAllBytes(nested)
                    } finally {
                        Files.deleteIfExists(nested)
                    }
                }
            }
        }
        if (replacements.isEmpty()) return false

        // Edit only descriptors in Tomcat's output, retaining its archive and signature handling.
        FileSystems.newFileSystem(archive, null as ClassLoader?).use { zip ->
            replacements.forEach { (name, bytes) -> Files.write(zip.getPath(name), bytes) }
        }
        return true
    }

    fun rewrite(original: ByteArray): ByteArray = rewrite(original, emptyMap())

    private fun rewrite(original: ByteArray, packageNames: Map<String, Set<String>>): ByteArray {
        val descriptor = ClassParser(original.inputStream(), "module-info.class").parse()
        if (descriptor.attributes.none { it is ModuleAttribute }) return original

        val pool = descriptor.constantPool
        val constants = pool.constantPool.toMutableList()
        val utf8Indices = constants.mapIndexedNotNull { index, constant ->
            (constant as? ConstantUtf8)?.let { it.bytes to index }
        }.toMap().toMutableMap()

        fun intern(target: String): Int =
            utf8Indices.getOrPut(target) {
                check(constants.size < 65535) { "Module descriptor constant pool is full" }
                val newIndex = constants.size
                constants.add(ConstantUtf8(target))
                pool.constantPool = constants.toTypedArray()
                newIndex
            }

        fun mappedName(index: Int, module: Boolean = false): Int {
            val name = pool.getConstantUtf8(index).bytes
            val target = if (module) Specification.MODULE_REPLACEMENTS[name] ?: EESpecProfiles.EE.convert(name)
                else EESpecProfiles.EE.convert(name)
            return if (target == name) index else intern(target)
        }

        val packageTargets = mutableMapOf<Int, List<Int>>()
        // Repoint typed constants rather than changing shared UTF8 entries. A module name can
        // share its spelling with a package, version or annotation string with different semantics.
        constants.toList().forEachIndexed { index, constant ->
            when (constant) {
                is ConstantModule -> constant.nameIndex = mappedName(constant.nameIndex, true)
                is ConstantPackage -> {
                    val name = pool.getConstantUtf8(constant.nameIndex).bytes
                    // Class-selective rules can move only part of a package, notably javax.annotation.
                    val names = packageNames[name] ?: setOf(EESpecProfiles.EE.convert(name))
                    if (names.first() != name) constant.nameIndex = intern(names.first())
                    packageTargets[index] = listOf(index) + names.drop(1).map { target ->
                        val nameIndex = intern(target)
                        check(constants.size < 65535) { "Module descriptor constant pool is full" }
                        val newIndex = constants.size
                        constants.add(ConstantPackage(nameIndex))
                        pool.constantPool = constants.toTypedArray()
                        newIndex
                    }
                }
                is ConstantClass -> constant.nameIndex = mappedName(constant.nameIndex)
            }
        }
        descriptor.attributes.filterIsInstance<Annotations>().forEach { annotations ->
            annotations.setAnnotationTable(annotations.annotationEntries.map {
                migrateAnnotation(it, pool, ::mappedName)
            }.toTypedArray())
        }

        val canonical = IntArray(constants.size) { it }
        val indices = mutableMapOf<Pair<Byte, String>, Int>()
        constants.forEachIndexed { index, constant ->
            val name = when (constant) {
                is ConstantModule -> constant.getBytes(pool)
                is ConstantPackage -> constant.getBytes(pool)
                is ConstantClass -> constant.getBytes(pool)
                else -> null
            }
            if (name != null) canonical[index] = indices.getOrPut(constant.tag to name) { index }
        }
        descriptor.attributes = descriptor.attributes.map { attribute ->
            when (attribute) {
                is ModuleAttribute -> ModuleAttributeMigration.rewrite(attribute, pool, canonical, packageTargets)
                is ModulePackages -> {
                    val packages = attribute.packageIndexTable.flatMap { packageTargets[it] ?: listOf(it) }
                        .map { canonical[it] }.distinct().toIntArray()
                    ModulePackages(attribute.nameIndex, 2 + 2 * packages.size, packages, pool)
                }
                else -> attribute
            }
        }.toTypedArray()
        val migrated = descriptor.bytes
        return if (original.contentEquals(migrated)) original else migrated
    }

    private fun migrateAnnotation(
        annotation: AnnotationEntry,
        pool: ConstantPool,
        mappedName: (Int, Boolean) -> Int
    ): AnnotationEntry {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeShort(mappedName(annotation.annotationTypeIndex, false))
            writeShort(annotation.numElementValuePairs)
            annotation.elementValuePairs.forEach {
                writeShort(it.nameIndex)
                migrateElement(it.value, pool, mappedName).dump(this)
            }
        }
        return AnnotationEntry.read(DataInputStream(bytes.toByteArray().inputStream()), pool, annotation.isRuntimeVisible)
    }

    private fun migrateElement(
        value: ElementValue,
        pool: ConstantPool,
        mappedName: (Int, Boolean) -> Int
    ): ElementValue = when (value) {
        is ClassElementValue -> ClassElementValue(value.elementValueType, mappedName(value.index, false), pool)
        is EnumElementValue -> EnumElementValue(value.elementValueType,
            mappedName(value.typeIndex, false), value.valueIndex, pool)
        is AnnotationElementValue -> AnnotationElementValue(value.elementValueType,
            migrateAnnotation(value.annotationEntry, pool, mappedName), pool)
        is ArrayElementValue -> ArrayElementValue(value.elementValueType,
            value.elementValuesArray.map { migrateElement(it, pool, mappedName) }.toTypedArray(), pool)
        else -> value
    }

    private companion object {
        val MULTI_RELEASE_DESCRIPTOR = Regex("META-INF/versions/[0-9]+/module-info\\.class")
        val MULTI_RELEASE_PREFIX = Regex("^META-INF/versions/[0-9]+/")
    }
}
