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

import org.apache.tomcat.jakartaee.ClassConverter
import org.apache.tomcat.jakartaee.EESpecProfiles
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

import static ModuleDescriptorTransformSpec.*

class ModuleDescriptorMigrationSpec extends Specification {
    private final migration = new ModuleDescriptorMigration()

    @TempDir
    File temporaryDirectory

    @Unroll
    def 'requirement merge preserves linkage semantics: #left and #right'() {
        when:
        def bytes = migration.rewrite(descriptor([
            ['javax.ws.rs.api', left], ['java.ws.rs', right], ['unrelated.module', 0]
        ]))
        def requirements = readDescriptor(bytes).module.requires

        then:
        requirements*.module == ['java.base', 'jakarta.ws.rs', 'unrelated.module']
        requirements[1].access == expected
        jdkCanRead(bytes)

        where:
        left                    | right                                              | expected
        0                       | 0                                                  | 0
        Opcodes.ACC_STATIC_PHASE | Opcodes.ACC_STATIC_PHASE                          | Opcodes.ACC_STATIC_PHASE
        Opcodes.ACC_STATIC_PHASE | 0                                                 | 0
        0                       | Opcodes.ACC_STATIC_PHASE                           | 0
        Opcodes.ACC_TRANSITIVE  | Opcodes.ACC_STATIC_PHASE                           | Opcodes.ACC_TRANSITIVE
        Opcodes.ACC_STATIC_PHASE | Opcodes.ACC_TRANSITIVE                            | Opcodes.ACC_TRANSITIVE
        Opcodes.ACC_STATIC_PHASE | (Opcodes.ACC_STATIC_PHASE + Opcodes.ACC_TRANSITIVE) | (Opcodes.ACC_STATIC_PHASE + Opcodes.ACC_TRANSITIVE)
    }

    def 'module identities, package directives, services and metadata are migrated and merged'() {
        given:
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V11, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        writer.visitSource('module-info.java', null)
        def module = writer.visitModule('javax.ws.rs.api', 0, '3.1.0')
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, '11')
        module.visitMainClass('javax/ws/rs/Provider')
        module.visitPackage('javax/ws/rs')
        module.visitPackage('jakarta/ws/rs')
        module.visitPackage('other')
        module.visitPackage('javax/ws/rs/ext')
        module.visitExport('javax/ws/rs', 0, 'java.ws.rs', 'jakarta.ws.rs.api', 'other.module')
        module.visitExport('jakarta/ws/rs', 0, 'another.module')
        module.visitOpen('javax/ws/rs/ext', 0, 'javax.ws.rs')
        module.visitOpen('jakarta/ws/rs/ext', 0)
        module.visitUse('javax/ws/rs/ext/MessageBodyReader')
        module.visitUse('jakarta/ws/rs/ext/MessageBodyReader')
        module.visitProvide('javax/ws/rs/ext/MessageBodyReader', 'javax/ws/rs/Provider')
        module.visitProvide('jakarta/ws/rs/ext/MessageBodyReader', 'jakarta/ws/rs/Provider', 'other/Provider')
        module.visitEnd()
        writer.visitEnd()

        when:
        def bytes = migration.rewrite(writer.toByteArray())
        def node = readDescriptor(bytes)
        def result = node.module

        then:
        node.version == Opcodes.V11
        node.sourceFile == 'module-info.java'
        result.name == 'jakarta.ws.rs'
        result.version == '3.1.0'
        result.requires.first().version == '11'
        result.mainClass == 'jakarta/ws/rs/Provider'
        result.packages == ['jakarta/ws/rs', 'other', 'jakarta/ws/rs/ext']
        result.exports.size() == 1
        result.exports.first().packaze == 'jakarta/ws/rs'
        result.exports.first().modules == ['jakarta.ws.rs', 'other.module', 'another.module']
        result.opens.size() == 1
        result.opens.first().packaze == 'jakarta/ws/rs/ext'
        !result.opens.first().modules
        result.uses == ['jakarta/ws/rs/ext/MessageBodyReader']
        result.provides.size() == 1
        result.provides.first().service == 'jakarta/ws/rs/ext/MessageBodyReader'
        result.provides.first().providers == ['jakarta/ws/rs/Provider', 'other/Provider']
        jdkCanRead(bytes)
    }

    def 'namespace conversion delegates to the same Tomcat converter as ordinary classes'() {
        given:
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V9, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        writer.visitSource('javax.ws.rs.java', null)
        def annotation = writer.visitAnnotation('Ljavax/ws/rs/Marker;', true)
        annotation.visit('literal', 'Ljavax/ws/rs/Marker;')
        annotation.visit('type', org.objectweb.asm.Type.getType('[Ljavax/ws/rs/Provider;'))
        annotation.visitEnum('choice', 'Ljavax/ws/rs/Choice;', 'VALUE')
        def array = annotation.visitArray('nested')
        def nested = array.visitAnnotation(null, 'Ljavax/ws/rs/Nested;')
        nested.visit('value', 'javax.ws.rs')
        nested.visitEnd()
        array.visitEnd()
        annotation.visitEnd()
        def module = writer.visitModule('javax.ws.rs.api', 0, 'javax.ws.rs')
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        module.visitEnd()
        writer.visitEnd()

        when:
        def ordinaryOutput = new ByteArrayOutputStream()
        new ClassConverter().convert('module-info.class', new ByteArrayInputStream(writer.toByteArray()),
            ordinaryOutput, EESpecProfiles.EE)
        def ordinary = readDescriptor(ordinaryOutput.toByteArray())
        def ordinaryValues = ordinary.visibleAnnotations.first().values.collate(2).collectEntries { [(it[0]): it[1]] }
        def bytes = migration.rewrite(writer.toByteArray())
        def node = readDescriptor(bytes)
        def result = node.visibleAnnotations.first()
        def values = result.values.collate(2).collectEntries { [(it[0]): it[1]] }

        then:
        node.sourceFile == ordinary.sourceFile
        node.module.version == ordinary.module.version
        node.module.name == 'jakarta.ws.rs'
        result.desc == 'Ljakarta/ws/rs/Marker;'
        values.literal == ordinaryValues.literal
        values.type.descriptor == '[Ljakarta/ws/rs/Provider;'
        values.choice.toList() == ['Ljakarta/ws/rs/Choice;', 'VALUE']
        values.nested.first().desc == 'Ljakarta/ws/rs/Nested;'
        values.nested.first().values == ordinaryValues.nested.first().values
        jdkCanRead(bytes)
    }

    def 'descriptor handling does not open nested archives or inspect ordinary classes'() {
        given:
        def archive = new File(temporaryDirectory, 'library.jar')
        def opaque = 'not an archive or class file'.bytes
        new JarOutputStream(new FileOutputStream(archive)).withCloseable { jar ->
            [
                'module-info.class': descriptor([['java.ws.rs', 0]]),
                'lib/opaque.jar': opaque,
                'example/Opaque.class': opaque
            ].each { name, bytes ->
                jar.putNextEntry(new JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }

        when:
        def changed = migration.rewriteArchive(archive.toPath())

        then:
        changed
        readDescriptor(entry(archive, 'module-info.class')).module.requires*.module == ['java.base', 'jakarta.ws.rs']
        entry(archive, 'lib/opaque.jar') == opaque
        entry(archive, 'example/Opaque.class') == opaque
    }

    def 'unaffected descriptors are returned byte for byte'() {
        given:
        def bytes = descriptor([['java.logging', 0], ['java.xml', 0]])

        expect:
        migration.rewrite(bytes).is(bytes)
        jdkCanRead(bytes)
    }

    def 'module names without known aliases follow the EE profile'() {
        expect:
        readDescriptor(migration.rewrite(descriptor([['javax.servlet.custom', 0]])))
            .module.requires.last().module == 'jakarta.servlet.custom'
    }
}
