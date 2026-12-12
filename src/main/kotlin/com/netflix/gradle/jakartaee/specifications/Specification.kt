/*
 * Copyright 2023 Netflix, Inc.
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

package com.netflix.gradle.jakartaee.specifications

import com.netflix.gradle.jakartaee.artifacts.*
import com.netflix.gradle.jakartaee.specifications.api.Api
import com.netflix.gradle.jakartaee.specifications.impl.Impl
import org.gradle.api.artifacts.CacheableRule
import org.gradle.api.artifacts.ComponentMetadataContext
import org.gradle.api.artifacts.ComponentMetadataRule
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.dsl.DependencyHandler

@CacheableRule
internal interface Specification : ComponentMetadataRule {

    companion object {
        val IMPLEMENTATIONS: List<Specification> = Api.IMPLEMENTATIONS + Impl.IMPLEMENTATIONS

        val MODULE_REPLACEMENTS: Map<String, String> by lazy {
            val targets = IMPLEMENTATIONS.associateWith { specification ->
                specification.coordinates.filter { specification.artifactType(it) != ArtifactType.EMBED }
                    .associateWith { coordinate ->
                        specification.implementationForSpecification(SpecificationVersion.EE10, coordinate).module.moduleName
                    }
            }
            val canonicalNames = targets.values.flatMap { it.values }.toSet()
            fun collect(specifications: List<Specification>): Map<String, String> {
                val replacements = mutableMapOf<String, String>()
                specifications.forEach { specification ->
                    targets.getValue(specification).forEach { (coordinate, target) ->
                        // Older releases without module metadata use the Maven artifact filename.
                        val automaticName = coordinate.name.replace(Regex("[^A-Za-z0-9]+"), ".").trim('.')
                        listOf(coordinate.moduleName, automaticName).forEach { source ->
                            if (source !in canonicalNames || source == target) {
                                val previous = replacements.put(source, target)
                                check(previous == null || previous == target) {
                                    "Conflicting module replacements for $source: $previous and $target"
                                }
                            }
                        }
                    }
                }
                return replacements
            }
            // Old bundles can share an API's identity. References to that shared name remain API references.
            collect(Impl.IMPLEMENTATIONS) + collect(Api.IMPLEMENTATIONS) + canonicalNames.associateWith { it }
        }
    }

    /**
     * The name of the specification, for example, servlet-api.
     */
    val name: String

    /**
     * Coordinates of the known implementations of this specification in order of preference.
     */
    val coordinates: List<ArtifactCoordinate>

    /**
     * Coordinates of known javax packages.
     */
    val javaxCoordinates: List<ArtifactCoordinate>

    /**
     * Coordinates of known jakarta packages.
     */
    val jakartaCoordinates: List<ArtifactCoordinate>

    val capabilityGroup: String

    fun artifactType(artifactCoordinate: ArtifactCoordinate): ArtifactType

    fun implementationVersionFor(artifactVersion: ArtifactVersionCoordinate): ArtifactVersion

    fun implementationForSpecification(specificationVersion: SpecificationVersion): ArtifactVersionCoordinate

    fun implementationForSpecification(
        specificationVersion: SpecificationVersion,
        coordinate: ArtifactCoordinate
    ): ArtifactVersionCoordinate = implementationForSpecification(specificationVersion)

    fun configureCapabilities(dependencies: DependencyHandler) {
        val components = dependencies.components
        coordinates.forEach { coordinate ->
            components.withModule(coordinate.notation, this::class.java)
        }
    }

    override fun execute(context: ComponentMetadataContext) {
        context.details.allVariants {
            withCapabilities {
                addCapability(capabilityGroup, name, context.details.id.version)
            }
        }
    }

    fun configureCapabilitiesResolution(configuration: Configuration) {
        val coordinateToOrdinal = coordinates
            .mapIndexed { index: Int, coordinate: ArtifactCoordinate -> coordinate to index }
            .toMap()
        val capability = "${capabilityGroup}:${name}"
        configuration.resolutionStrategy
            .capabilitiesResolution
            .withCapability(capability) {
                // selectHighestVersion but using the specification version provided by the artifact
                because("Provides the highest EE specification version")
                val candidate = candidates
                    .filter { it.id is ModuleComponentIdentifier }
                    .sortedByDescending {
                        val coordinate = it.toCoordinate()
                        coordinateToOrdinal[coordinate.module]
                    }.maxBy {
                        val coordinate = it.toCoordinate()
                        if (artifactType(coordinate.module) == ArtifactType.EMBED) {
                            because("Provides an embedded EE API and implementation")
                            // Embedded implementations win regardless of specification/package provided
                            ArtifactVersion(Integer.MAX_VALUE.toString())
                        } else {
                            implementationVersionFor(coordinate)
                        }
                    }

                select(candidate)
            }
    }

    fun substitute(configuration: Configuration) {
        configuration.resolutionStrategy.dependencySubstitution {
            javaxCoordinates.forEach { coordinate ->
                val jakartaImplementation = implementationForSpecification(SpecificationVersion.EE10, coordinate)
                val from = module(coordinate.notation)
                val to = module(jakartaImplementation.notation)
                substitute(from).using(to).because("At least Jakarta EE 10 is required")
            }
        }
    }

}
