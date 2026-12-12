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

package com.netflix.gradle.jakartaee.specifications.api

import com.netflix.gradle.jakartaee.artifacts.ArtifactCoordinate
import com.netflix.gradle.jakartaee.artifacts.ArtifactVersion
import com.netflix.gradle.jakartaee.specifications.SpecificationVersion

internal class ServerPages : ContainerProvidedApi(
    "jsp-api",
    JAVAX,
    JAVAX_COORDINATES,
    JAKARTA,
    JAKARTA_COORDINATES,
    SPECIFICATION_TO_JSP_VERSION
) {
    companion object {
        private val GLASSFISH = ArtifactCoordinate("org.glassfish", "javax.servlet.jsp", moduleName = "javax.servlet.jsp") // Repackaged OSGi bundle, appears to be EE 6
        private val JAVAX_2_0 = ArtifactCoordinate("javax.servlet", "jsp-api", moduleName = "jsp.api") // 2.0
        private val JAVAX_2_X = ArtifactCoordinate("javax.servlet.jsp", "jsp-api", moduleName = "jsp.api") // 2.0 through 2.2
        private val JAVAX = ArtifactCoordinate("javax.servlet.jsp", "javax.servlet.jsp-api", moduleName = "javax.servlet.jsp.api") // 2.2.1 through 2.3.3
        private val JAKARTA = ArtifactCoordinate("jakarta.servlet.jsp", "jakarta.servlet.jsp-api") // 2.3.4 and later

        private val TOMCAT_5 = ArtifactCoordinate("tomcat", "jsp-api", moduleName = "jsp.api") // 5.0.x though 5.5.x
        private val TOMCAT_6 = ArtifactCoordinate("org.apache.tomcat", "jsp-api", moduleName = "jsp.api") // 6.0.x
        private val TOMCAT = ArtifactCoordinate("org.apache.tomcat", "tomcat-jsp-api", moduleName = "jakarta.servlet.jsp") // 7.0.0 and later

        private val SPECIFICATION_TO_JSP_VERSION = mapOf(
            SpecificationVersion.EE7 to ArtifactVersion("2.3.0"),
            SpecificationVersion.EE8 to ArtifactVersion("2.3.0"),
            SpecificationVersion.EE9 to ArtifactVersion("3.0.0"),
            SpecificationVersion.EE9_1 to ArtifactVersion("3.0.0"),
            SpecificationVersion.EE10 to ArtifactVersion("3.1.1"),
        )

        private val JAVAX_COORDINATES = listOf(
            GLASSFISH,
            TOMCAT_5,
            TOMCAT_6,
            TOMCAT,
            JAVAX_2_0,
            JAVAX_2_X,
            JAVAX,
        )

        private val JAKARTA_COORDINATES = listOf(
            JAKARTA,
            TOMCAT_EMBED,
        )
    }
}
