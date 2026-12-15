param(
    [string]$BuildToolsDir = "$PSScriptRoot\..\buildtools",
    [string]$Version = "",
    [string]$GroupId = "dev.pillowmc",
    [string]$ArtifactId = "pillowmc-api",
    [switch]$SkipJavadoc,
    [switch]$SkipSources,
    [switch]$VerifyApiOnly
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$registry = Get-Content (Join-Path $repoRoot "versions.json") -Raw | ConvertFrom-Json
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = if ($env:PILLOW_MC_VERSION) { $env:PILLOW_MC_VERSION } else { $registry.defaultVersion }
}
$verEntry = $registry.versions.PSObject.Properties[$Version]
if (-not $verEntry) {
    throw "Unknown PillowMC version '$Version'"
}
$versionDir = Join-Path $repoRoot ($verEntry.Value.dir -replace '/', '\')
$descriptor = Get-Content (Join-Path $versionDir "version.json") -Raw | ConvertFrom-Json

$bt = (Resolve-Path $BuildToolsDir).Path
$spigotApi = Join-Path $bt "Spigot\Spigot-API"
if (-not (Test-Path $spigotApi)) {
    throw "Spigot-API not found at $spigotApi"
}

$jdkFolder = ".tools\jdk$($descriptor.java)"
$localJdk = Get-ChildItem (Join-Path $repoRoot $jdkFolder) -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $localJdk) {
    $localJdk = Get-ChildItem (Join-Path $repoRoot ".tools\jdk25") -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
}
if ($localJdk) {
    $env:JAVA_HOME = $localJdk.FullName
    $env:PATH = "$($localJdk.FullName)\bin;$env:PATH"
}
$mvn = (Get-ChildItem "$bt\apache-maven-*\bin\mvn.cmd" -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
if (-not $mvn) {
    $mvn = (Get-ChildItem (Join-Path $repoRoot ".tools\buildtools-*\apache-maven-*\bin\mvn.cmd") -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
}
if (-not $mvn) { $mvn = "mvn" }

$apiVersion = $descriptor.spigotVersion
$origPom = Get-Content (Join-Path $spigotApi "pom.xml") -Raw
if ($origPom -notmatch ("<version>" + [regex]::Escape($apiVersion) + "</version>")) {
    throw "Spigot-API pom.xml version does not match versions/$Version/version.json ($apiVersion)"
}

Write-Host "Building PillowMC API ($GroupId`:$ArtifactId`:$apiVersion) from $spigotApi..."

$goals = @("package")
if (-not $SkipSources) { $goals += "source:jar-no-fork" }
if (-not $SkipJavadoc) { $goals += "javadoc:jar" }

& $mvn -f "$spigotApi\pom.xml" @goals -DskipTests -Ddoclint=none
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$targetDir = Join-Path $spigotApi "target"
$mainJar = Join-Path $targetDir "spigot-api-$apiVersion.jar"
$sourcesJar = Join-Path $targetDir "spigot-api-$apiVersion-sources.jar"
$javadocJar = Join-Path $targetDir "spigot-api-$apiVersion-javadoc.jar"
if (-not (Test-Path $mainJar)) {
    throw "Expected compiled API JAR missing: $mainJar"
}

$features = @()
if ($descriptor.apiFeatures) { $features = @($descriptor.apiFeatures) }
$hasDxApi = $features -contains "developer-api"
$hasDxEvents = $features -contains "dx-events"

# Verify BEFORE installing to local Maven repository so broken artifacts are never published
if ($VerifyApiOnly) {
    Write-Host "Verifying API-only plugin compilation under --release 17 against built artifact (zero NMS/CraftBukkit on classpath)..."
    $shadedJar = Join-Path $targetDir "spigot-api-$apiVersion-shaded.jar"
    $cpJar = if (Test-Path $shadedJar) { $shadedJar } else { $mainJar }
    $tmp = Join-Path ([IO.Path]::GetTempPath()) ("pillow-api-check-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    try {
        $probeSrc = Join-Path $tmp "ApiOnlyPluginProbe.java"
        if ($hasDxApi -and $hasDxEvents) {
            $probeCode = @'
import dev.pillowmc.api.PillowApi;
import dev.pillowmc.api.event.player.PlayerPickupExperienceEvent;
import dev.pillowmc.api.event.player.PlayerPostRespawnEvent;
import dev.pillowmc.api.event.server.ServerTickEndEvent;
import dev.pillowmc.api.event.server.ServerTickStartEvent;
import java.io.IOException;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandMap;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;

public final class ApiOnlyPluginProbe implements Listener {
    public void exercise(World world, Player player, PersistentDataContainer pdc) throws IOException {
        CommandMap map = Bukkit.getCommandMap();
        boolean stopping = Bukkit.isStopping();
        String mc = Bukkit.getMinecraftVersion();
        boolean hasDx = PillowApi.isFeatureSupported(PillowApi.FEATURE_DEVELOPER_API);
        ItemStack stack = new ItemStack(Material.DIAMOND, 2).asOne().add(3).subtract(1);
        stack.editMeta(meta -> meta.setDisplayName(mc + ":" + stopping + ":" + hasDx + ":" + (map != null)));
        byte[] rawItem = stack.serializeAsBytes();
        ItemStack roundTrip = ItemStack.deserializeBytes(rawItem);
        byte[] rawPdc = pdc.serializeToBytes();
        pdc.readFromBytes(rawPdc, false);
        world.getEntity(UUID.randomUUID());
        int pc = world.getPlayerCount() + world.getEntityCount();
        player.sendActionBar("Brand=" + player.getClientBrandName() + " count=" + pc + " empty=" + roundTrip.isEmpty());
    }

    @EventHandler public void onStart(ServerTickStartEvent e) { e.getTickNumber(); }
    @EventHandler public void onEnd(ServerTickEndEvent e) { e.getTickDuration(); e.getTimeRemaining(); }
    @EventHandler public void onRespawn(PlayerPostRespawnEvent e) { e.getRespawnedLocation(); e.isBedSpawn(); e.isAnchorSpawn(); }
    @EventHandler public void onXp(PlayerPickupExperienceEvent e) { e.getExperienceOrb(); e.setCancelled(true); }
}
'@
        } else {
            $probeCode = @'
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;

public final class ApiOnlyPluginProbe {
    public void exercise(World world, Entity entity) {
        double[] tps = Bukkit.getTPS();
        world.getChunkAtAsync(0, 0);
        entity.teleportAsync(entity.getLocation());
        if (tps.length != 3) throw new IllegalStateException();
    }
}
'@
        }
        [IO.File]::WriteAllText($probeSrc, $probeCode, [Text.UTF8Encoding]::new($false))
        & javac --release 17 -cp $cpJar -d $tmp $probeSrc
        if ($LASTEXITCODE -ne 0) {
            throw "API-only compilation check failed!"
        }
        if ($descriptor.sharedApiGroups -and $descriptor.sharedApiGroups.Count -gt 0) {
            $apiClass = Join-Path $targetDir "classes\dev\pillowmc\api\PillowApi.class"
            $bytes = [IO.File]::ReadAllBytes($apiClass)
            $major = ([int]$bytes[6] -shl 8) -bor [int]$bytes[7]
            if ($major -ne 61) {
                throw "Expected Java 17 classfile major version 61 for PillowApi.class, got $major"
            }
            Write-Host "API-only --release 17 probe & Java 17 bytecode verification (major=$major) PASSED!"
        } else {
            Write-Host "API-only --release 17 baseline probe PASSED!"
        }
    } finally {
        Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# Build a clean POM with distinct PillowMC coordinates while preserving Spigot-API dependencies
$customPom = $origPom `
    -replace '<groupId>org\.spigotmc</groupId>', "<groupId>$GroupId</groupId>" `
    -replace '<artifactId>spigot-api</artifactId>', "<artifactId>$ArtifactId</artifactId>" `
    -replace '<name>Spigot-API</name>', "<name>PillowMC-API</name>" `
    -replace '<url>https://www\.spigotmc\.org/</url>', "<url>https://christianwdev.github.io/PillowMC/</url>"
$stagePom = Join-Path $targetDir "$ArtifactId-$apiVersion.pom"
[IO.File]::WriteAllText($stagePom, $customPom, [Text.UTF8Encoding]::new($false))

$installArgs = @(
    "install:install-file",
    "-Dfile=$mainJar",
    "-DpomFile=$stagePom",
    "-DgroupId=$GroupId",
    "-DartifactId=$ArtifactId",
    "-Dversion=$apiVersion",
    "-Dpackaging=jar"
)
if ((-not $SkipSources) -and (Test-Path $sourcesJar)) {
    $installArgs += "-Dsources=$sourcesJar"
}
if ((-not $SkipJavadoc) -and (Test-Path $javadocJar)) {
    $installArgs += "-Djavadoc=$javadocJar"
}

& $mvn @installArgs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host ""
Write-Host "Installed distinct PillowMC API artifact to local Maven repository:"
Write-Host "  Maven:  <groupId>$GroupId</groupId> <artifactId>$ArtifactId</artifactId> <version>$apiVersion</version>"
Write-Host "  Gradle: compileOnly(`"$GroupId`:$ArtifactId`:$apiVersion`")"
