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

import com.netflix.gradle.jakartaee.artifacts.ArtifactCoordinate
import com.netflix.gradle.jakartaee.specifications.Specification
import com.netflix.gradle.jakartaee.specifications.SpecificationVersion
import com.netflix.gradle.jakartaee.specifications.impl.XmlBind
import spock.lang.Specification as SpockSpecification
import spock.lang.Unroll

class SpecificationModuleNamesSpec extends SpockSpecification {
    private final conventions = Specification.getField('Companion').get(null)
    def 'module metadata defaults to the group without changing coordinate identity'() {
        given:
        def ordinary = new ArtifactCoordinate('example.api', 'api')
        def explicit = new ArtifactCoordinate('example.api', 'api', 'different.module')

        expect:
        ordinary.moduleName == 'example.api'
        explicit.moduleName == 'different.module'
        ordinary == explicit
        ordinary.hashCode() == explicit.hashCode()
        ordinary.notation == explicit.notation
    }

    @Unroll
    def 'module reference #source follows the specification replacement #target'() {
        expect:
        new ModuleDescriptorMigration().rewrite(ModuleDescriptorTransformSpec.descriptor([[source, 0]]))
            .with { ModuleDescriptorTransformSpec.readDescriptor(it).module.requires.last().module } == target

        where:
        source                          | target
        'java.ws.rs'                    | 'jakarta.ws.rs'
        'java.json'                     | 'jakarta.json'
        'javax.jms.api'                 | 'jakarta.messaging'
        'javax.enterprise.concurrent.api' | 'jakarta.concurrency'
        'cdi.api'                       | 'jakarta.cdi'
        'java.mail'                     | 'org.eclipse.angus.mail'
        'javax.mail'                    | 'jakarta.mail'
        'javax.activation'              | 'org.eclipse.angus.activation'
        'jakarta.activation'            | 'jakarta.activation'
        'jakarta.mail'                  | 'jakarta.mail'
        'org.apache.tomcat.embed.core'  | 'org.apache.tomcat.embed.core'
        'org.glassfish.jaxb.runtime'    | 'org.glassfish.jaxb.runtime'
        'jaxb.runtime'                  | 'org.glassfish.jaxb.runtime'
        'com.sun.xml.bind'              | 'com.sun.xml.bind'
        'jaxb.impl'                     | 'com.sun.xml.bind'
    }

    @Unroll
    def 'JAXB replacement retains coordinate metadata for #group:#name'() {
        when:
        def target = new XmlBind().implementationForSpecification(
            SpecificationVersion.EE10, new ArtifactCoordinate(group, name))

        then:
        target.module.notation == group + ':' + name
        target.module.moduleName == expectedModule
        target.version.toString() == '4.0.0'

        where:
        group                | name           | expectedModule
        'org.glassfish.jaxb' | 'jaxb-runtime' | 'org.glassfish.jaxb.runtime'
        'com.sun.xml.bind'   | 'jaxb-impl'    | 'com.sun.xml.bind'
    }

    @Unroll
    def 'EE10 #kind #name uses observed module #expected'() {
        given:
        def group = kind == 'API' ? 'com.netflix.gradle.jakartaee' : 'com.netflix.gradle.jakartaee-impl'
        def specification = conventions.getIMPLEMENTATIONS().find { it.capabilityGroup == group && it.name == name }

        expect:
        specification.implementationForSpecification(
            com.netflix.gradle.jakartaee.specifications.SpecificationVersion.EE10).module.moduleName == expected

        where:
        kind | name | expected
        'API' | 'activation-api' | 'jakarta.activation'
        'API' | 'annotation-api' | 'jakarta.annotation'
        'API' | 'auth.message-api' | 'jakarta.security.auth.message'
        'API' | 'authorization-api' | 'jakarta.security.jacc'
        'API' | 'batch-api' | 'jakarta.batch'
        'API' | 'enterprise.cdi-api' | 'jakarta.cdi'
        'API' | 'enterprise.concurrent-api' | 'jakarta.concurrency'
        'API' | 'enterprise.deploy-api' | 'jakarta.enterprise.deploy.api'
        'API' | 'el-api' | 'jakarta.el'
        'API' | 'inject-api' | 'jakarta.inject'
        'API' | 'interceptor-api' | 'jakarta.interceptor'
        'API' | 'ejb-api' | 'jakarta.ejb'
        'API' | 'json-api' | 'jakarta.json'
        'API' | 'json.bind-api' | 'jakarta.json.bind'
        'API' | 'management.j2ee-api' | 'jakarta.management.j2ee.api'
        'API' | 'mail-api' | 'jakarta.mail'
        'API' | 'jms-api' | 'jakarta.messaging'
        'API' | 'persistence-api' | 'jakarta.persistence'
        'API' | 'resource-api' | 'jakarta.resource'
        'API' | 'ws.rs-api' | 'jakarta.ws.rs'
        'API' | 'security.enterprise-api' | 'jakarta.security'
        'API' | 'faces-api' | 'jakarta.faces.api'
        'API' | 'jsp-api' | 'jakarta.servlet.jsp'
        'API' | 'servlet-api' | 'jakarta.servlet'
        'API' | 'jsp.jstl-api' | 'jakarta.servlet.jsp.jstl'
        'API' | 'transaction-api' | 'jakarta.transaction'
        'API' | 'validation-api' | 'jakarta.validation'
        'API' | 'jws-api' | 'jakarta.jws'
        'API' | 'websocket-api' | 'jakarta.websocket'
        'API' | 'websocket-client-api' | 'jakarta.websocket.client'
        'API' | 'xml.bind-api' | 'jakarta.xml.bind'
        'API' | 'xml.registry-api' | 'jakarta.xml.registry.api'
        'API' | 'xml.rpc-api' | 'jakarta.xml.rpc.api'
        'API' | 'xml.soap-api' | 'jakarta.xml.soap'
        'API' | 'xml.ws-api' | 'jakarta.xml.ws'
        'Implementation' | 'activation' | 'org.eclipse.angus.activation'
        'Implementation' | 'json' | 'jakarta.json'
        'Implementation' | 'mail' | 'org.eclipse.angus.mail'
        'Implementation' | 'faces' | 'jakarta.faces'
        'Implementation' | 'xml.bind' | 'com.sun.xml.bind'
    }

    def 'canonical module identities are preserved and replacement derivation has no conflicting aliases'() {
        expect:
        conventions.getIMPLEMENTATIONS().every { spec ->
            spec.coordinates.every { coordinate ->
                def target = spec.implementationForSpecification(SpecificationVersion.EE10, coordinate).module.moduleName
                conventions.getMODULE_REPLACEMENTS()[target] == target
            }
        }
    }
}
