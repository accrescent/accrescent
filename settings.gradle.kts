// SPDX-FileCopyrightText: © 2021 The Accrescent Contributors
//
// SPDX-License-Identifier: Apache-2.0

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                maven {
                    name = "buf"
                    url = uri("https://buf.build/gen/maven")
                }
            }
            filter {
                includeGroup("build.buf.gen")
            }
        }
    }
}
pluginManagement {
    includeBuild("server/build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "Accrescent"
include(":app")
include(":server")
include(":server:detekt-rules")

includeBuild("server/testdata")
