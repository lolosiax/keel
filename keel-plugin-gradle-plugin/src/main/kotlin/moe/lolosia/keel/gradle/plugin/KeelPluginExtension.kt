package moe.lolosia.keel.gradle.plugin

import org.gradle.api.Action
import org.gradle.api.Project

/**
 * `.keel` 打包扩展。
 *
 * 默认把 `src/commonMain/resources` 作为资源，`plugin.json` 放在包根；
 * `targets` 为空时按当前宿主选择（Windows → mingwX64，Linux ARM → linuxArm64）。
 * 显式开启 [executable] 时，同一个工程额外产出一个内嵌 bundle 的单文件 exe。
 */
open class KeelPluginExtension(private val project: Project) {

    var enabled: Boolean = true

    /** 包根 manifest 的源文件。 */
    var manifest: String = "src/commonMain/resources/plugin.json"

    /** 取哪个构建类型的 sharedLib：`DEBUG` / `RELEASE`。 */
    var buildType: String = "DEBUG"

    /** 输出文件名；默认 `<project>-<version>.keel`。 */
    var packageName: String? = null

    /** 是否自动给 `commonMainImplementation` 加 `keel-classpath-full`。 */
    var autoAddClasspathFull: Boolean = true

    /**
     * 是否自动补齐插件实现的通用依赖与 opt-in：
     * `commonMain` 的 `keel-api`、`plugin.json` 声明 database 时的 `keel-database-api`，
     * 以及 C 互操作 / uuid / 时间 / 编码这几个实验性 API。
     */
    var autoStandardDependencies: Boolean = true

    /** 自动添加的版本；默认取 project.version。 */
    var keelVersion: String? = null

    /** 参与打包的目标；为空则取宿主目标。 */
    val targets: MutableList<String> = mutableListOf()

    /** 额外资源目录；统一放进包内 `resources/`。 */
    val resources: MutableList<String> = mutableListOf()

    /** 单 exe 产出配置；默认关闭。 */
    val executable: KeelExecutableExtension = KeelExecutableExtension(project)

    /**
     * `keelRun` 用的 Host 可执行文件；为空时按 `keelVersion` 从 Maven 取
     * `moe.lolosia.keel:keel-host-<target>:<version>@zip`。
     */
    var runHostExecutable: String? = null

    /**
     * 本地 Host 的位置表目录（`*.keel-debug`）。
     *
     * 用 [runHostExecutable] 指向本地 debug Host 时必须一起配，否则 IDE 里
     * Host 源码上的断点因为没有 `locationId` 映射而不会命中。
     */
    var runHostDebugDir: String? = null

    /**
     * 指向本仓库 `keel-host` 的本地 debug 产物（联调 Host 源码时用）。
     *
     * 可执行文件与位置表必须来自同一次构建，否则 Host 源码上的断点没有 `locationId`。
     */
    fun localHost(
        executable: String = defaultLocalHostExecutable(),
        debugDir: String = "../keel-host/build/keel-debug",
    ) {
        runHostExecutable = executable
        runHostDebugDir = debugDir
    }

    /**
     * `@KeelPluginMain` 的类名；仅 JVM 调试回路使用。
     *
     * JVM 不生成 C 入口，Host 通过 `plugin.json.mainClass` 反射加载插件类。
     */
    var jvmMainClass: String? = null

    /**
     * `keelRun` 的 HTTP 端口；`null` 表示关闭 HTTP（传 `--http=off`）。
     *
     * 命令行 `-Pkeel.run.port=` 优先，取值 `0..65535` 或 `off`。
     */
    var runPort: Int? = 7191

    /** `keelRun` 的 `--serve-ms`；为空表示常驻，命令行 `-Pkeel.run.serveMs=` 优先。 */
    var runServeMillis: Long? = null

    /** `keelRun` 的工作目录；默认 `build/keel-run`。 */
    var runWorkDir: String = "build/keel-run"

    /** 额外塞进运行目录的 `.keel` 工件坐标（能力包 / 依赖插件）。 */
    val runPlugins: MutableList<String> = mutableListOf()

    /**
     * 额外塞进运行目录的本地 `.keel` 产物路径。
     *
     * 用于不同独立构建之间的联调：对方的包还没发布到 Maven，但已经构建出产物。
     * 文件必须已存在；缺失时 `keelPrepareRun` 会报出需要先构建哪个工程。
     */
    val runPluginFiles: MutableList<String> = mutableListOf()

    /** `keelRun` 启动 Host 时注入的环境变量。 */
    val runEnvironment: MutableMap<String, String> = mutableMapOf()

    /** 追加给 Host 的命令行参数。 */
    val runArguments: MutableList<String> = mutableListOf()

    fun target(name: String) {
        targets += name
    }

    /**
     * 本次构建实际打包的目标：`-Pkeel.targets` 优先，否则用构建脚本里的 `target(...)`。
     *
     * 读取时解析而不是在 afterEvaluate 里改写 [targets]，这样单 exe（bundle）与
     * `.keel` 打包看到的是同一份结果，不受两个插件 afterEvaluate 顺序影响。
     */
    fun selectedTargets(): List<String> {
        val override = (project.findProperty("keel.targets") as String?)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        return override.ifEmpty { targets }
    }

    fun targets(vararg names: String) {
        targets += names
    }

    fun resources(vararg paths: String) {
        resources += paths
    }

    fun executable(action: Action<KeelExecutableExtension>) {
        action.execute(executable)
    }

    /** 追加一个运行期 `.keel` 工件，例如 `moe.lolosia.keel:keel-database-mariadb:0.1.0-SNAPSHOT@keel`。 */
    fun runPlugin(coordinate: String) {
        runPlugins += coordinate
    }

    /** 追加一个本地 `.keel` 产物，例如 `../keel-example-dog/build/keel/mingwX64/keel-example-dog.keel`。 */
    fun runPluginFile(path: String) {
        runPluginFiles += path
    }

    fun runEnv(name: String, value: String) {
        runEnvironment[name] = value
    }

    fun runArg(value: String) {
        runArguments += value
    }
}

/** 本仓库默认的本地 debug Host；Windows 的产物带 `.exe`。 */
private fun defaultLocalHostExecutable(): String {
    val target = hostTargetName()
    val fileName = if (target == "mingwX64") "keel-host.exe" else "keel-host"
    return "../keel-host/build/bin/$target/debugExecutable/$fileName"
}
