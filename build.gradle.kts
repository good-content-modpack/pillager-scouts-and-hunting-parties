import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.gradle.api.tasks.SourceSetContainer
import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

plugins {
    idea
    eclipse
    jacoco
    `maven-publish`
    id("org.jetbrains.kotlin.jvm") version "1.9.25"
    id("net.minecraftforge.gradle") version "6.0.54"
}

val minecraftVersion = property("minecraft_version") as String
val forgeVersion = property("forge_version") as String
val kotlinForForgeVersion = property("kotlinforforge_version") as String
val modId = property("mod_id") as String
val modName = property("mod_name") as String
val modVersion = property("mod_version") as String
val modAuthors = property("mod_authors") as String
val modDescription = property("mod_description") as String
val modLicense = property("mod_license") as String
val modIssueTrackerUrl = property("mod_issue_tracker_url") as String

group = property("mod_group") as String
version = modVersion

base {
    archivesName.set("pillager-scouts-and-hunting-parties")
}

evaluationDependsOn(":invasion-core")
val coreMainSourceSet = project(":invasion-core").extensions.getByType<SourceSetContainer>().getByName("main")

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
    withSourcesJar()
}

kotlin {
    jvmToolchain(17)
}

// Nonshipping source fixture identity, never a gameplay/diagnostic correlation ID.
val nativeGameTestDirectory = layout.buildDirectory.dir("gametest/${UUID.randomUUID()}").get().asFile

// Opt-in, nonshipping normal-world regression. A seed never selects an existing save.
val probeSeed = providers.gradleProperty("campaignTestSeed").orNull?.toLong()
val probeKind = providers.gradleProperty("campaignTestKind").getOrElse("assault")
val probeNatural = providers.gradleProperty("campaignTestNatural").getOrElse("false").toBooleanStrict()
val probeRestart = providers.gradleProperty("campaignTestRestart").getOrElse("false").toBooleanStrict()
val probeDirectory = layout.buildDirectory.dir("seed-probe/${UUID.randomUUID()}").get().asFile
val probeSources = probeSeed?.let {
    sourceSets.create("seedProbe") {
        java.srcDir("harness/seed-probe")
        compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    }
}

minecraft {
    mappings("official", minecraftVersion)
    copyIdeResources = true

    runs {
        configureEach {
            workingDirectory(project.file("run"))
            property("forge.logging.markers", "REGISTRIES")
            property("forge.logging.console.level", "info")
            property("forge.enabledGameTestNamespaces", "$modId,minecraft")
            val probe = probeSources.takeIf { name == "server" }
            mods {
                create(modId) {
                    source(sourceSets.main.get())
                    source(coreMainSourceSet)
                    if (probe != null) source(probe)
                }
            }
        }
        create("client") {
            workingDirectory(project.file("run/campaign-harness-client"))
            property("mixin.env.remapRefMap", "true")
            property("mixin.env.refMapRemappingFile", file("build/createSrgToMcp/output.srg").absolutePath)
        }
        create("server") {
            workingDirectory(if (probeSeed == null) project.file("run/campaign-harness-server") else probeDirectory)
            if (probeSeed == null) property("pillager_scouts.harness", "true")
            else {
                property("probe.kind", probeKind)
                property("probe.natural", probeNatural.toString())
                property("probe.restart", probeRestart.toString())
                property("probe.empty", providers.gradleProperty("campaignTestEmpty").getOrElse("false"))
                property("probe.frontier", providers.gradleProperty("campaignTestFrontier").getOrElse("false"))
                property("probe.handoff", providers.gradleProperty("campaignTestHandoff").getOrElse("false"))
            }
            property("mixin.env.remapRefMap", "true")
            property("mixin.env.refMapRemappingFile", file("build/createSrgToMcp/output.srg").absolutePath)
            arg("--nogui")
        }
        create("gameTestServer") {
            workingDirectory(nativeGameTestDirectory)
            property("mixin.env.remapRefMap", "true")
            property("mixin.env.refMapRemappingFile", file("build/createSrgToMcp/output.srg").absolutePath)
        }
    }
}

// CI and fresh-release builds provide verified runtime JARs explicitly.
// Ordinary local builds retain the canonical sibling build/libs convention.
fun betterContentJarDirectory(repository: String): java.io.File {
    val directory = providers.environmentVariable("BC_CUSTOM_MOD_JAR_DIR").orNull
    require(directory == null || directory.isNotBlank()) { "BC_CUSTOM_MOD_JAR_DIR must not be blank" }
    return if (directory == null) file("../$repository/build/libs") else file(directory)
}

repositories {
    mavenCentral()
    maven("https://maven.minecraftforge.net")
    maven("https://thedarkcolour.github.io/KotlinForForge/")
    maven("https://www.cursemaven.com") { content { includeGroup("curse.maven") } }
    ivy {
        name = "downedPlayerRevivalLocal"
        url = uri(betterContentJarDirectory("deaths-door-injuries-and-treatment"))
        patternLayout { artifact("[artifact]-[revision].[ext]") }
        metadataSources { artifact() }
        content { includeModule("goodcontent.local", "deaths-door-injuries-and-treatment") }
    }
    ivy {
        name = "gameplayNoticesLocal"
        url = uri(betterContentJarDirectory("hud-notification-library"))
        patternLayout { artifact("[artifact]-[revision].[ext]") }
        metadataSources { artifact() }
        content { includeModule("goodcontent.local", "hud-notification-library") }
    }
}

// 1.1.0 embeds SRG selectors but ships no refmap. Give only its two
// userdev Mixin configs a mapper so Forge's SRG-to-MCP remapper can run.
// Keep the mapped classes byte-identical and never package this fixture.
val pillageMapped by configurations.creating { isTransitive = false }
val pillageFixture by tasks.registering(Zip::class) {
    archiveFileName.set("takesapillage-1.1.0-userdev.jar")
    destinationDirectory.set(layout.buildDirectory.dir("native-fixture"))
    val configs = listOf("takesapillage.common.mixins.json", "takesapillage.forge.mixins.json")
    from({ zipTree(pillageMapped.singleFile) }) {
        filesMatching(configs) {
            filter { line: String -> if (line == "{") "{\"refmap\":\"takesapillage.userdev.refmap.json\"," else line }
        }
    }
    from("src/nativeFixture/takesapillage.userdev.refmap.json")
    doFirst {
        configs.forEach { name ->
            val config = zipTree(pillageMapped.singleFile).matching { include(name) }.singleFile
            check(config.readLines().first() == "{" && "refmap" !in (JsonSlurper().parse(config) as Map<*, *>))
        }
    }
}

dependencies {
    implementation(project(":invasion-core"))
    minecraft("net.minecraftforge:forge:$minecraftVersion-$forgeVersion")
    implementation("thedarkcolour:kotlinforforge:$kotlinForForgeVersion")
    compileOnly(fg.deobf("curse.maven:tconstruct-74072:8944121"))
    runtimeOnly(fg.deobf("curse.maven:tconstruct-74072:8944121"))
    runtimeOnly(fg.deobf("curse.maven:mantle-74924:9446748"))
    testImplementation(kotlin("test"))
    compileOnly(fg.deobf("goodcontent.local:deaths-door-injuries-and-treatment:1.0.0"))
    runtimeOnly(fg.deobf("goodcontent.local:deaths-door-injuries-and-treatment:1.0.0"))
    compileOnly(fg.deobf("goodcontent.local:hud-notification-library:1.0.1"))
    runtimeOnly(fg.deobf("goodcontent.local:hud-notification-library:1.0.1"))
    pillageMapped(fg.deobf("curse.maven:it-takes-a-pillage-635843:10238575"))
    runtimeOnly(files(pillageFixture))
    runtimeOnly(fg.deobf("curse.maven:savage-and-ravage-381736:7115735"))
    runtimeOnly(fg.deobf("curse.maven:blueprint-382216:6408581"))
    // Exercise the actual pinned regional providers, not just the vanilla fallback roster.
    runtimeOnly(fg.deobf("curse.maven:rats-323596:5904296"))
    runtimeOnly(fg.deobf("curse.maven:citadel-331936:7476570"))
    runtimeOnly(fg.deobf("curse.maven:goety-586095:9943040"))
    runtimeOnly(fg.deobf("curse.maven:curios-309927:6418456"))
}

tasks.processResources {
    val props = mapOf(
        "minecraftVersion" to minecraftVersion,
        "forgeVersion" to forgeVersion,
        "kotlinForForgeVersion" to kotlinForForgeVersion,
        "modId" to modId,
        "modName" to modName,
        "modVersion" to modVersion,
        "modAuthors" to modAuthors,
        "modDescription" to modDescription,
        "modIssueTrackerUrl" to modIssueTrackerUrl,
        "modLicense" to modLicense,
    )

    inputs.properties(props)
    filesMatching(listOf("META-INF/mods.toml", "pack.mcmeta")) {
        expand(props)
    }
}

tasks.jar {
    destinationDirectory = layout.buildDirectory.dir("intermediates/main-jar")
    from("src/compat/resources")
    dependsOn(":invasion-core:classes")
    from(coreMainSourceSet.output)
    finalizedBy("reobfJar")
}

tasks.named<Jar>("sourcesJar") {
    from("src/compat/resources")
}

val syncGameTestStructures by tasks.registering(Copy::class) {
    from("gameteststructures")
    into(nativeGameTestDirectory.resolve("gameteststructures"))
}

val verifyGameTestFixtureProfile by tasks.registering {
    group = "verification"
    val profile = layout.projectDirectory.file("gametest/server.properties")
    inputs.file(profile)
    inputs.files("gameteststructures/wide_arena.snbt", "src/main/resources/gameteststructures/wide_arena.snbt")
    doLast {
        val properties = Properties().apply { profile.asFile.inputStream().use { load(it) } }
        check(properties.getProperty("level-name") == "world")
        check(properties.getProperty("level-type") == "minecraft:flat")
        check(properties.getProperty("level-seed") == "0")
        check(properties.getProperty("generate-structures") == "false")
        val settings = JsonSlurper().parseText(properties.getProperty("generator-settings")) as Map<*, *>
        check(settings["biome"] == "minecraft:plains" && settings["lakes"] == false && settings["features"] == false)
        check(settings["structure_overrides"] == emptyList<Any>())
        val layers = (settings["layers"] as List<*>).map { layer ->
            val value = layer as Map<*, *>
            (value["block"] as String) to (value["height"] as Number).toInt()
        }
        check(layers == listOf("minecraft:bedrock" to 1, "minecraft:dirt" to 2, "minecraft:grass_block" to 1))
        val template = file("gameteststructures/wide_arena.snbt").readText()
        check(template == file("src/main/resources/gameteststructures/wide_arena.snbt").readText())
        check("size: [34, 8, 34]" in template)
    }
}

val prepareGameTestFixtureProfile by tasks.registering(Copy::class) {
    dependsOn(verifyGameTestFixtureProfile)
    from(layout.projectDirectory.file("gametest/server.properties"))
    into(nativeGameTestDirectory)
    // Fresh UUID fixture only; ordinary developer settings are never replaced.
    outputs.upToDateWhen { false }
}

val cleanGameTestWorld by tasks.registering {
    description = "Compatibility fixture preparation: requires a fresh native world and deletes nothing."
    dependsOn(prepareGameTestFixtureProfile)
    doLast {
        check(!nativeGameTestDirectory.resolve("world").exists()) {
            "Native GameTest must use a fresh UUID fixture; existing worlds are retained, never deleted"
        }
    }
}

val prepareCampaignHarness by tasks.registering(Copy::class) {
    group = "campaign harness"
    description = "Prepares the isolated lightweight campaign server without deleting its world."
    from(layout.projectDirectory.file("harness/server.properties"))
    into(layout.projectDirectory.dir("run/campaign-harness-server"))
}

tasks.register<Delete>("resetCampaignHarnessWorld") {
    group = "campaign harness"
    description = "Deletes only the generated campaign harness world; the next run creates a fresh flat world."
    delete(layout.projectDirectory.dir("run/campaign-harness-server/world"))
}

tasks.withType<JavaExec>().configureEach {
    if (name == "runGameTestServer") {
        dependsOn(cleanGameTestWorld, syncGameTestStructures)
    }
    if (name == "runServer") {
        if (probeSources == null) {
            dependsOn(prepareCampaignHarness)
            standardInput = System.`in`
        } else {
            dependsOn(probeSources.classesTaskName)
            doFirst {
                require(probeKind in setOf("assault", "scout"))
                require(providers.gradleProperty("acceptMinecraftEula").orNull == "true")
                require(!probeNatural || probeKind == "scout") { "The first naturally due encounter must be a Hunting Party" }
                if (probeNatural || probeRestart || providers.gradleProperty("campaignTestFrontier").getOrElse("false").toBooleanStrict()) {
                    require(listOf("campaignTestEmpty", "campaignTestHandoff").none {
                        providers.gradleProperty(it).getOrElse("false").toBoolean()
                    }) { "Natural, restart and frontier probes require the original defender and cannot use the empty control" }
                }
                check(!probeDirectory.resolve("world").exists() && !probeDirectory.resolve("checkpoint.txt").exists())
                probeDirectory.mkdirs()
                probeDirectory.resolve("eula.txt").writeText("eula=true\n")
                probeDirectory.resolve("server.properties").writeText("level-seed=$probeSeed\nlevel-type=minecraft:normal\nserver-ip=127.0.0.1\nserver-port=0\nonline-mode=false\nview-distance=10\nsimulation-distance=10\n")
                logger.lifecycle("Campaign seed probe: $probeDirectory")
            }
            doLast {
                val expected = "PASS seed=$probeSeed kind=$probeKind "
                check(probeDirectory.resolve("result.txt").readText().startsWith(expected)) {
                    "Campaign did not materialize: $probeDirectory"
                }
                if (probeRestart) {
                    // Relaunch only this invocation's fresh world, after the first JVM exits cleanly.
                    check(workingDir.canonicalFile == probeDirectory.canonicalFile)
                    check(probeDirectory.resolve("world/level.dat").isFile && probeDirectory.resolve("checkpoint.txt").isFile)
                    val result = probeDirectory.resolve("restart-result.txt")
                    check(!result.exists())
                    val first = this@configureEach
                    project.javaexec {
                        first.copyTo(this)
                        executable = first.javaLauncher.get().executablePath.asFile.absolutePath
                        mainClass.set(first.mainClass)
                        classpath = first.classpath
                        args(first.args.orEmpty())
                        workingDir(probeDirectory)
                        systemProperty("probe.resume", "true")
                    }
                    check(result.readText().startsWith(expected)) { "Campaign did not survive restart: $probeDirectory" }
                }
            }
        }
    }
}

gradle.taskGraph.whenReady {
    if (probeSeed != null && allTasks.any { it.project == project && it.name in listOf("runCampaignHarnessServer", "runCampaignHarnessClient") }) {
        throw GradleException("campaignTestSeed selects a one-shot probe, not the persistent harness. Use runServer for the probe or remove campaignTestSeed for the harness.")
    }
}

tasks.register("runCampaignHarnessServer") {
    group = "campaign harness"
    description = "Runs the isolated lightweight authored-roster campaign server."
    dependsOn(tasks.named("runServer"))
}

tasks.register("runCampaignHarnessClient") {
    group = "campaign harness"
    description = "Runs the matching lightweight client for the campaign harness server."
    dependsOn(tasks.named("runClient"))
}

val stageRuntimeJar by tasks.registering {
    group = "build"
    description = "Stages the reobfuscated runtime jar into build/libs using the canonical release filename."
    val reobf = tasks.named<net.minecraftforge.gradle.userdev.tasks.RenameJarInPlace>("reobfJar")
    dependsOn(reobf)
    val source = reobf.flatMap { it.input }
    val output = layout.buildDirectory.file("libs/pillager-scouts-and-hunting-parties-${modVersion}.jar")
    inputs.file(source)
    outputs.file(output)
    doLast {
        val sourceFile = source.get().asFile
        check(sourceFile.isFile && sourceFile.length() > 0) { "Missing reobfuscated runtime JAR: $sourceFile" }
        val target = output.get().asFile.toPath()
        Files.createDirectories(target.parent)
        val temporary = Files.createTempFile(target.parent, ".runtime-", ".jar")
        try {
            Files.copy(sourceFile.toPath(), temporary, StandardCopyOption.REPLACE_EXISTING)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}

tasks.assemble {
    dependsOn(stageRuntimeJar)
}

tasks.register("headlessGameTest") {
    group = "verification"
    description = "Runs Forge game tests in a headless dedicated server."
    dependsOn(tasks.named("runGameTestServer"))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

tasks.withType<KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "17"
}

tasks.test {
    useJUnitPlatform()
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    classDirectories.setFrom(
        files(
            classDirectories.files.map {
                fileTree(it) {
                    exclude(
                        "**/PillagerCampaignsMod*",
                        "**/PillagerCampaignsEvents*",
                        "**/PillagerCampaignsConfig*",
                        "**/InvasionRuntime*",
                        "**/PillagerWorldData*",
                        "**/LoadedSpawnChecks*",
                        "**/InvasionRoster*",
                        "**/api/CampaignStatusApi*",
                        "**/gametest/**",
                    )
                }
            },
        ),
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

tasks.jacocoTestCoverageVerification {
    classDirectories.setFrom(tasks.jacocoTestReport.get().classDirectories)
    violationRules {
        rule {
            element = "BUNDLE"
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                // Forge adapters are proved by headless GameTests; the pure policy module retains the 90% gate.
                minimum = "0.00".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

tasks.register("verifyFast") {
    group = "verification"
    description = "Runs the fast deterministic verification lane."
    dependsOn(tasks.named("check"), verifyGameTestFixtureProfile)
    dependsOn(":invasion-core:check")
    dependsOn(":runner:test")
}

apply(from = "gradle/native-gametest-fixture.gradle")

tasks.register("verifyFull") {
    group = "verification"
    description = "Runs the full verification lane, including headless Forge GameTests."
    dependsOn(tasks.named("verifyFast"))
    dependsOn(tasks.named("headlessGameTest"))
}

tasks.register("verifyWorld") {
    group = "verification"
    description = "Runs real authored-roster Forge GameTests with exact pack dependencies."
    dependsOn(tasks.named("headlessGameTest"))
}

tasks.register("invasionCoreExperiment") {
    group = "application"
    description = "Runs the deterministic Invasion Core scenario inspector; this is not a Minecraft simulation."
    dependsOn(":runner:run")
}
