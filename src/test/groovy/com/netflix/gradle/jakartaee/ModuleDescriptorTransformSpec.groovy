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

import org.gradle.api.JavaVersion
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import spock.lang.Unroll
import spock.lang.Requires

import javax.tools.ToolProvider
import java.util.concurrent.TimeUnit

import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

class ModuleDescriptorTransformSpec extends AbstractMigrationSpec {
    static final List<String> REST_ALIASES = [
        'javax.ws.rs.api', 'java.ws.rs', 'javax.ws.rs', 'jakarta.ws.rs', 'jakarta.ws.rs.api'
    ]

    @Unroll
    def 'requirements that collide after migration are merged at #path'() {
        given:
        def original = descriptor(REST_ALIASES.collect { [it, Opcodes.ACC_STATIC_PHASE] }, version)
        fixtureJar(path, original)
        assert readDescriptor(original).module.requires.size() == 6
        assert jdkCanRead(original)

        when:
        def output = resolvedRuntimeClasspathFiles().first()
        def bytes = entry(output, path)
        def node = readDescriptor(bytes)

        then:
        output.name == 'descriptor-jakartaee.jar'
        node.version == version
        node.module.requires*.module == ['java.base', 'jakarta.ws.rs']
        node.module.requires.last().access == Opcodes.ACC_STATIC_PHASE
        jdkCanRead(bytes)

        where:
        path                                    | version
        'module-info.class'                     | Opcodes.V9
        'META-INF/versions/11/module-info.class' | Opcodes.V11
    }

    @Unroll
    def 'service declarations and implementation bytecode migrate together with in-memory archives #inMemory'() {
        given:
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V9, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule('example.provider', 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        module.visitRequire('java.ws.rs', 0, null)
        module.visitPackage('example')
        module.visitProvide('javax/ws/rs/ext/MessageBodyReader', 'example/Provider')
        module.visitEnd()
        writer.visitEnd()
        def provider = new ClassWriter(0)
        provider.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, 'example/Provider', null,
            'java/lang/Object', ['javax/ws/rs/ext/MessageBodyReader'] as String[])
        provider.visitEnd()
        fixtureJar('module-info.class', writer.toByteArray(), [
            'example/Provider.class': provider.toByteArray(),
            'META-INF/TEST.SF': 'signature'.bytes,
            'META-INF/TEST.RSA': 'signature'.bytes,
            'unchanged.txt': 'untouched'.bytes
        ])
        if (inMemory) buildFile << '\njakartaeeMigration { transformInMemory() }\n'

        when:
        def output = resolvedRuntimeClasspathFiles().first()
        def bytes = entry(output, 'module-info.class')
        def implementation = readDescriptor(entry(output, 'example/Provider.class'))

        then:
        readDescriptor(bytes).module.provides.first().service == 'jakarta/ws/rs/ext/MessageBodyReader'
        implementation.interfaces == ['jakarta/ws/rs/ext/MessageBodyReader']
        new String(entry(output, 'unchanged.txt')) == 'untouched'
        jdkCanRead(bytes)
        new JarFile(output, false).withCloseable { jar ->
            assert jar.getJarEntry('META-INF/TEST.SF') == null
            assert jar.getJarEntry('META-INF/TEST.RSA') == null
            assert jar.manifest.entries.isEmpty()
            true
        }

        where:
        inMemory << [false, true]
    }

    def 'descriptor-only alias changes survive and transforms are reused with the configuration cache'() {
        given:
        fixtureJar('module-info.class', descriptor([['java.ws.rs', 0]]))

        when:
        def first = runTasks('resolveRuntimeClasspath', '--info')
        def output = new File(new File(projectDir, 'build/runtimeClasspath-files.txt').text.trim())
        def modified = output.lastModified()
        def second = runTasks('resolveRuntimeClasspath', '--info')

        then:
        first.output.contains('Configuration cache entry stored')
        second.output.contains('Configuration cache entry reused')
        output.name == 'descriptor-jakartaee.jar'
        readDescriptor(entry(output, 'module-info.class')).module.requires*.module == ['java.base', 'jakarta.ws.rs']
        output.lastModified() == modified
        !second.output.contains('migration.skip')
    }

    def 'Jackson compatibility requirements produce a JDK-readable descriptor'() {
        given:
        buildFile << """
dependencies {
    implementation('com.fasterxml.jackson.jaxrs:jackson-jaxrs-json-provider:2.22.3') { transitive = false }
}
"""

        when:
        def output = resolvedRuntimeClasspathFiles().first()
        def bytes = entry(output, 'META-INF/versions/11/module-info.class')
        def module = readDescriptor(bytes).module
        def provider = readDescriptor(entry(output, 'com/fasterxml/jackson/jaxrs/json/JacksonJsonProvider.class'))

        then:
        jdkCanRead(bytes)
        module.requires.count { it.module == 'jakarta.ws.rs' } == 1
        !module.requires.any { it.module in ['javax.ws.rs.api', 'java.ws.rs', 'javax.ws.rs', 'jakarta.ws.rs.api'] }
        module.provides*.service.containsAll(['jakarta/ws/rs/ext/MessageBodyReader', 'jakarta/ws/rs/ext/MessageBodyWriter'])
        provider.visibleAnnotations*.desc.contains('Ljakarta/ws/rs/ext/Provider;')
    }

    def 'descriptors in nested archives are migrated'() {
        given:
        def nested = new ByteArrayOutputStream()
        new JarOutputStream(nested).withCloseable { jar ->
            jar.putNextEntry(new JarEntry('module-info.class'))
            jar.write(descriptor(REST_ALIASES.collect { [it, Opcodes.ACC_STATIC_PHASE] }))
            jar.closeEntry()
        }
        fixtureJar('module-info.class', descriptor([['java.logging', 0]]), ['lib/provider.jar': nested.toByteArray()])

        when:
        def output = resolvedRuntimeClasspathFiles().first()
        def nestedOutput = new File(projectDir, 'nested.jar')
        nestedOutput.bytes = entry(output, 'lib/provider.jar')
        def bytes = entry(nestedOutput, 'module-info.class')

        then:
        readDescriptor(bytes).module.requires*.module == ['java.base', 'jakarta.ws.rs']
        jdkCanRead(bytes)
    }

    def 'unaffected descriptor artifacts are not replaced'() {
        given:
        def original = descriptor([['java.logging', 0]])
        fixtureJar('module-info.class', original)

        when:
        def output = resolvedRuntimeClasspathFiles().first()

        then:
        output.name == 'descriptor.jar'
        entry(output, 'module-info.class') == original
    }

    @Requires({ JavaVersion.current().isJava9Compatible() })
    @Unroll
    def 'migrated service resolves and loads on the module path at #path'() {
        given:
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V9, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule('example.provider', 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        module.visitRequire('java.ws.rs', 0, null)
        module.visitPackage('example')
        module.visitProvide('javax/ws/rs/ext/MessageBodyReader', 'example/Provider')
        module.visitEnd()
        writer.visitEnd()
        fixtureJar(path, writer.toByteArray(), ['example/Provider.class': readerImplementation()])
        buildFile << "\ndependencies { implementation 'javax.ws.rs:javax.ws.rs-api:2.1.1' }\n"

        when:
        def files = resolvedRuntimeClasspathFiles()
        def output = runModuleProbe(files, 'jakarta.ws.rs', true)

        then:
        output.contains('resolved jakarta.ws.rs')
        output.contains('service returned migrated')

        where:
        path << ['module-info.class', 'META-INF/versions/11/module-info.class']
    }

    @Requires({ JavaVersion.current().isJava9Compatible() })
    def 'mandatory JMS requirement resolves to the actual replacement module'() {
        given:
        fixtureJar('module-info.class', descriptor([['javax.jms.api', 0]]))
        buildFile << "\ndependencies { implementation 'javax.jms:javax.jms-api:2.0.1' }\n"

        expect:
        runModuleProbe(resolvedRuntimeClasspathFiles(), 'jakarta.messaging', false)
            .contains('resolved jakarta.messaging')
    }

    @Requires({ JavaVersion.current().isJava9Compatible() })
    @Unroll
    def 'JAXB requirement #sourceModule resolves without changing packaging #coordinate'() {
        given:
        fixtureJar('module-info.class', descriptor([[sourceModule, 0]]))
        buildFile << "\ndependencies { implementation '${coordinate}:${version}' }\n"

        when:
        def files = resolvedRuntimeClasspathFiles()
        def consumer = files.find { it.name.startsWith('descriptor') }
        def requirements = readDescriptor(entry(consumer, 'module-info.class')).module.requires*.module
        def coordinates = new File(projectDir, 'build/runtimeClasspath-coordinates.txt').readLines()

        then:
        requirements == ['java.base', expectedModule]
        coordinates.contains(coordinate + ':' + expectedVersion)
        runModuleProbe(files, expectedModule, false).contains('resolved ' + expectedModule)

        where:
        coordinate                        | version | sourceModule                 | expectedModule               | expectedVersion
        'org.glassfish.jaxb:jaxb-runtime' | '2.3.0' | 'org.glassfish.jaxb.runtime' | 'org.glassfish.jaxb.runtime' | '4.0.0'
        'org.glassfish.jaxb:jaxb-runtime' | '4.0.0' | 'org.glassfish.jaxb.runtime' | 'org.glassfish.jaxb.runtime' | '4.0.0'
        'org.glassfish.jaxb:jaxb-runtime' | '4.0.7' | 'org.glassfish.jaxb.runtime' | 'org.glassfish.jaxb.runtime' | '4.0.7'
        'org.glassfish.jaxb:jaxb-runtime' | '2.3.0' | 'jaxb.runtime'               | 'org.glassfish.jaxb.runtime' | '4.0.0'
        'com.sun.xml.bind:jaxb-impl'      | '2.3.0' | 'com.sun.xml.bind'           | 'com.sun.xml.bind'           | '4.0.0'
        'com.sun.xml.bind:jaxb-impl'      | '4.0.0' | 'com.sun.xml.bind'           | 'com.sun.xml.bind'           | '4.0.0'
        'com.sun.xml.bind:jaxb-impl'      | '4.0.1' | 'com.sun.xml.bind'           | 'com.sun.xml.bind'           | '4.0.1'
        'com.sun.xml.bind:jaxb-impl'      | '2.3.0' | 'jaxb.impl'                  | 'com.sun.xml.bind'           | '4.0.0'
    }

    @Requires({ JavaVersion.current().isJava9Compatible() })
    @Unroll
    def 'package directives follow selective annotation conversion with retained classes #retainUnconverted'() {
        given:
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V9, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule('example.provider', 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        module.visitPackage('javax/annotation')
        module.visitExport('javax/annotation', 0)
        module.visitEnd()
        writer.visitEnd()
        def entries = [:]
        def names = retainUnconverted ? ['Resource', 'Nonnull'] : ['Resource']
        names.each { name ->
            def annotation = new ClassWriter(0)
            annotation.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ANNOTATION,
                'javax/annotation/' + name, null, 'java/lang/Object', ['java/lang/annotation/Annotation'] as String[])
            annotation.visitEnd()
            entries['javax/annotation/' + name + '.class'] = annotation.toByteArray()
        }
        fixtureJar('module-info.class', writer.toByteArray(), entries)

        when:
        def files = resolvedRuntimeClasspathFiles()
        def migrated = readDescriptor(entry(files.first(), 'module-info.class')).module

        then:
        migrated.exports*.packaze.toSet() == expectedPackages
        migrated.packages.toSet() == expectedPackages
        runModuleProbe(files, 'example.provider', false).contains('resolved example.provider')

        where:
        retainUnconverted | expectedPackages
        false             | ['jakarta/annotation'].toSet()
        true              | ['jakarta/annotation', 'javax/annotation'].toSet()
    }

    private static byte[] readerImplementation() {
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, 'example/Provider', null,
            'java/lang/Object', ['javax/ws/rs/ext/MessageBodyReader'] as String[])
        def constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, '<init>', '()V', null, null)
        constructor.visitCode()
        constructor.visitVarInsn(Opcodes.ALOAD, 0)
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, 'java/lang/Object', '<init>', '()V', false)
        constructor.visitInsn(Opcodes.RETURN)
        constructor.visitMaxs(1, 1)
        constructor.visitEnd()
        def readable = writer.visitMethod(Opcodes.ACC_PUBLIC, 'isReadable',
            '(Ljava/lang/Class;Ljava/lang/reflect/Type;[Ljava/lang/annotation/Annotation;Ljavax/ws/rs/core/MediaType;)Z', null, null)
        readable.visitCode()
        readable.visitInsn(Opcodes.ICONST_1)
        readable.visitInsn(Opcodes.IRETURN)
        readable.visitMaxs(1, 5)
        readable.visitEnd()
        def read = writer.visitMethod(Opcodes.ACC_PUBLIC, 'readFrom',
            '(Ljava/lang/Class;Ljava/lang/reflect/Type;[Ljava/lang/annotation/Annotation;Ljavax/ws/rs/core/MediaType;Ljavax/ws/rs/core/MultivaluedMap;Ljava/io/InputStream;)Ljava/lang/Object;', null, null)
        read.visitCode()
        read.visitLdcInsn('migrated')
        read.visitInsn(Opcodes.ARETURN)
        read.visitMaxs(1, 7)
        read.visitEnd()
        writer.visitEnd()
        writer.toByteArray()
    }

    private String runModuleProbe(List<File> files, String expectedModule, boolean loadService) {
        def directory = new File(projectDir, 'probe')
        directory.mkdirs()
        def source = new File(directory, 'ModuleProbe.java')
        source.text = '''
import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.module.*;
import java.lang.reflect.Type;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

public class ModuleProbe {
    public static void main(String[] args) throws Exception {
        Path[] paths = Arrays.stream(args[0].split(Pattern.quote(File.pathSeparator)))
            .map(Paths::get).toArray(Path[]::new);
        ModuleFinder finder = ModuleFinder.of(paths);
        Configuration configuration = ModuleLayer.boot().configuration()
            .resolveAndBind(finder, ModuleFinder.of(), Set.of("example.provider"));
        ModuleLayer layer = ModuleLayer.boot().defineModulesWithOneLoader(configuration,
            ClassLoader.getSystemClassLoader());
        if (!layer.findModule(args[1]).isPresent()) throw new AssertionError("Missing " + args[1]);
        System.out.println("resolved " + args[1]);
        if (Boolean.parseBoolean(args[2])) {
            ClassLoader loader = layer.findLoader("jakarta.ws.rs");
            Class<?> service = loader.loadClass("jakarta.ws.rs.ext.MessageBodyReader");
            Object provider = ServiceLoader.load(layer, service).iterator().next();
            if (!provider.getClass().getModule().getName().equals("example.provider"))
                throw new AssertionError("Provider not loaded from migrated module");
            Object value = service.getMethod("readFrom", Class.class, Type.class, Annotation[].class,
                loader.loadClass("jakarta.ws.rs.core.MediaType"),
                loader.loadClass("jakarta.ws.rs.core.MultivaluedMap"), InputStream.class)
                .invoke(provider, String.class, String.class, new Annotation[0], null, null,
                    new ByteArrayInputStream(new byte[0]));
            if (!"migrated".equals(value)) throw new AssertionError(value);
            System.out.println("service returned " + value);
        }
    }
}
'''
        def errors = new ByteArrayOutputStream()
        assert ToolProvider.systemJavaCompiler.run(null, null, errors,
            '-d', directory.absolutePath, source.absolutePath) == 0: errors.toString('UTF-8')
        def java = new File(System.getProperty('java.home'), 'bin/java').absolutePath
        def log = new File(directory, 'output.txt')
        def process = new ProcessBuilder(java, '-cp', directory.absolutePath, 'ModuleProbe',
            files*.absolutePath.join(File.pathSeparator), expectedModule, loadService.toString())
            .redirectErrorStream(true).redirectOutput(log).start()
        def finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        assert finished: 'Module probe timed out'
        assert process.exitValue() == 0: log.text
        log.text
    }

    private void fixtureJar(String path, byte[] descriptor, Map<String, byte[]> extraEntries = [:]) {
        def libs = new File(projectDir, 'libs')
        libs.mkdirs()
        def manifest = new Manifest()
        manifest.mainAttributes.putValue('Manifest-Version', '1.0')
        manifest.mainAttributes.putValue('Multi-Release', 'true')
        manifest.entries.put(path, new java.util.jar.Attributes())
        manifest.entries.get(path).putValue('SHA-256-Digest', 'fake-digest')
        new JarOutputStream(new FileOutputStream(new File(libs, 'descriptor.jar')), manifest).withCloseable { jar ->
            jar.putNextEntry(new JarEntry(path))
            jar.write(descriptor)
            jar.closeEntry()
            extraEntries.each { name, bytes ->
                jar.putNextEntry(new JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
        buildFile << "\ndependencies { implementation files('libs/descriptor.jar') }\n"
    }

    static byte[] descriptor(List<List> requirements, int version = Opcodes.V9) {
        def writer = new ClassWriter(0)
        writer.visit(version, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule('example.provider', 0, '1.0')
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        requirements.each { module.visitRequire(it[0] as String, it[1] as int, null) }
        module.visitEnd()
        writer.visitEnd()
        writer.toByteArray()
    }

    static ClassNode readDescriptor(byte[] bytes) {
        def node = new ClassNode()
        new ClassReader(bytes).accept(node, 0)
        node
    }

    static byte[] entry(File file, String path) {
        new JarFile(file, false).withCloseable { jar ->
            jar.getInputStream(jar.getJarEntry(path)).withCloseable { it.bytes }
        }
    }

    static boolean jdkCanRead(byte[] bytes) {
        // The plugin and its test suite still support Java 8.
        if (JavaVersion.current().isJava9Compatible()) {
            Class.forName('java.lang.module.ModuleDescriptor').getMethod('read', InputStream)
                .invoke(null, new ByteArrayInputStream(bytes))
        }
        true
    }
}
