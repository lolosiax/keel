package moe.lolosia.keel.gradle.common

import moe.lolosia.keel.gradle.classpath.KeelKlibResourcesExtension
import org.gradle.api.Action

/** `keel { klibResources { ... } }`；只有应用了 `moe.lolosia.keel.klib` 才存在。 */
val KeelExtension.klibResources: KeelKlibResourcesExtension
    get() = get(KeelKlibResourcesExtension::class.java)

fun KeelExtension.klibResources(action: Action<KeelKlibResourcesExtension>) =
    action.execute(klibResources)
