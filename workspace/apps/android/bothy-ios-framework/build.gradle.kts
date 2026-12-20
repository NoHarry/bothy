import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

group = "cc.noharry.bothy"

kotlin {
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
    }

    val xcf = XCFramework("BothyMobileUi")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "BothyMobileUi"
            isStatic = true
            xcf.add(this)
        }
    }

    sourceSets {
        iosMain.dependencies {
            implementation(project(":bothy-ui"))
            implementation(project(":bothy-client"))
            implementation(project(":bothy-mobile-core"))
        }
    }
}
