# Distant Decorations

[![Modrinth](https://img.shields.io/modrinth/v/distant-decorations?label=Modrinth)](https://modrinth.com/mod/distant-decorations)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.2%20%7C%2026.3%20%7C%2026.4%20%7C%2026.4.1-brightgreen.svg)](#supported-versions)
[![License](https://img.shields.io/badge/License-MPL--2.0-blue.svg)](LICENSE.md)

Distant Decorations is a Fabric library that lets other mods show block-entity decorations, such as paintings and picture frames, far past the vanilla render distance. By default a client sees decorations up to 512 chunks (8,192 blocks) away, and the server accepts requests for up to 1,024 chunks (16,384 blocks).

It doesn't add anything on its own. A mod that wants distant rendering registers a provider on the server, which captures a small description of each block entity, and a renderer on the client, which draws that description cheaply. [Really Fast Paintings](https://github.com/justbecauseph/fast-paintings) and [Camerapture](https://github.com/justbecauseph/camerapture) both do this.

Install it on the server and on the client.

## Supported versions

Each Minecraft version has its own branch and major version. The Distant Decorations API is identical on all of them, so the code that calls it doesn't change between versions. Minecraft's own APIs do change, so build each version of your mod against the matching Minecraft and Distant Decorations versions.

| Minecraft | Distant Decorations | Branch | Fabric Loader | Fabric API | Java |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 26.4.1 | 4.x | `26.4.1` (`main`) | >= 0.20.1 | >= 0.170.1 | 25 |
| 26.4 | 3.x | `26.4` | >= 0.20.1 | >= 0.169.2 | 25 |
| 26.3 | 2.x | `26.3` | >= 0.19.5 | >= 0.161.0 | 25 |
| 26.2 | 1.x | `26.2` | >= 0.19.3 | any | 25 |

Fixes go to every branch that has the bug, and each branch gets its own release. Download the build for your Minecraft version from [Modrinth](https://modrinth.com/mod/distant-decorations/versions).

## How it works

The server keeps an index of every decoration it has captured, saved per world. Block entity changes are picked up as they happen: `setChanged` on the block entity, and additions and removals on the chunk. Chunks that [Chunky](https://modrinth.com/mod/chunky) pre-generates are indexed as well; Chunky finishes chunks off the main thread, so their block entities are handed back to the server thread before they're added.

The world is split into regions of 32x32 chunks. Every 5 seconds the server writes up to 10 changed regions to disk, and drops a region from memory once no player is subscribed to it and it hasn't been used for 60 seconds. Anything still unsaved is written when the world unloads or the server stops.

Each client subscribes to the regions around it. The server sends each region's full contents nearest region first, split into packets, and holds that traffic to roughly 128 KiB per tick per player (the limit uses an estimate of packet size). After that only changes are sent, and they go out right away.

On the client, each region is divided into cells of 4x4 chunks, so whole cells can be skipped when they're out of view. Payloads are decoded once, when they arrive, rather than every frame. Each frame, decorations are culled by distance, by frustum, and by how small they would appear on screen, then the best candidates are picked by `projectedPixelSize * 1000 - distance` until the per-frame budget is spent. The `benchmark` task times the distance, size and selection steps of that loop (not frustum culling or drawing) and fails if p99 reaches 5 ms with 50,000 decorations.

When you get close enough that the real block entity's own renderer would draw it (its `shouldRender` check, or vanilla's 64 blocks if it has no renderer), the distant copy is hidden and the real one takes over. The distant copy keeps drawing until the real block entity has actually arrived in the loaded chunk, so nothing disappears while the chunk syncs.

Distant Decorations never touches block entity ticking, so it can run alongside OptimisedBlockEntities.

## Commands

Client commands:

- `/ddc stats` shows the active settings, how many regions and decorations the client holds, and a breakdown of the last frame: rendered, far-LOD scaled, hidden in favor of the live block entity, and culled by distance, size, frustum or budget.
- `/ddc toggle` turns distant rendering on or off on this client.

Server commands:

- `/dd stats` shows loaded regions, indexed decorations, total adds and removals, snapshots and deltas sent, and an estimate of the bytes sent in snapshots.
- `/dd toggle` stops or resumes sending decoration records to clients. It requires gamemaster permission.

## Configuration

Settings are JVM system properties, for example `-Ddistantdecorations.subscription_radius_chunks=256`.

| Property | Default | What it does |
| :--- | :--- | :--- |
| `distantdecorations.subscription_radius_chunks` | `512` | How far around the player, in chunks, the client asks the server for decorations. Independent of the vanilla render distance. The server clamps requests to 16-1,024. |
| `distantdecorations.max_render_distance` | radius x 16 | Farthest distance, in blocks, the client draws a decoration. 8,192 at the default radius. |
| `distantdecorations.min_projected_pixel_size` | `0.10` | Decorations smaller than this many pixels on screen are culled, unless their renderer sets its own threshold. |
| `distantdecorations.client_rendering_disabled` | `false` | Starts the client with distant rendering turned off. `/ddc toggle` turns it back on. |
| `distantdecorations.disabled` | `false` | On the server, the flag `/dd toggle` flips: new decoration records stop being sent, but are still captured and indexed. On a client, turns distant rendering off. `/dd toggle` only changes the server's copy, so on a dedicated server clients keep drawing what they already have. |
| `distantdecorations.provider.<namespace>.<path>.disabled` | `false` | Server only. Stops sending decorations of one type. They are still captured and indexed. |
| `distantdecorations.provider.<namespace>.disabled` | `false` | Server only. Same, for every type in a namespace. |

## Writing an integration

Add the library from the Modrinth Maven repository as a compile-only dependency, and mark it optional in your `fabric.mod.json` (`"suggests"` or `"recommends"`) if your mod should also work without it. Pick the version that matches your Minecraft version from the table above.

```groovy
repositories {
    maven {
        url = "https://api.modrinth.com/maven"
        content { includeGroup "maven.modrinth" }
    }
}

dependencies {
    compileOnly "maven.modrinth:distant-decorations:4.0.0" // Minecraft 26.4.1
}
```

An integration has three parts: a `DecorationType` that says how to write and read your data, a server-side `DecorationProvider` that captures it from your block entity, and a client-side `DecorationClientRenderer` that draws it. A payload can be at most 16 KiB.

### Type and provider (server)

```java
public record MyCustomData(Identifier texture, Direction facing, int width, int height, int packedLight) {}

public class MyCustomProvider implements DecorationProvider<MyCustomData> {
    public static final DecorationType<MyCustomData> TYPE = new DecorationType<>(
        Identifier.fromNamespaceAndPath("mymod", "custom_deco"),
        (data, buf) -> {
            buf.writeIdentifier(data.texture());
            buf.writeByte(data.facing().get2DDataValue());
            buf.writeVarInt(data.width());
            buf.writeVarInt(data.height());
            buf.writeInt(data.packedLight());
        },
        buf -> new MyCustomData(
            buf.readIdentifier(),
            Direction.from2DDataValue(buf.readByte()),
            buf.readVarInt(),
            buf.readVarInt(),
            buf.readInt()
        )
    );

    @Override
    public DecorationType<MyCustomData> type() { return TYPE; }

    @Override
    public boolean matches(BlockEntity be) { return be instanceof MyCustomBlockEntity; }

    @Override
    public MyCustomData capture(ServerLevel level, BlockPos pos, BlockEntity be) {
        MyCustomBlockEntity custom = (MyCustomBlockEntity) be;
        return new MyCustomData(custom.getTexture(), custom.getFacing(), custom.getWidth(), custom.getHeight(), getPackedLight(level, pos));
    }

    @Override
    public AABB calculateBounds(ServerLevel level, BlockPos pos, MyCustomData data) {
        return new AABB(pos);
    }
}
```

### Renderer (client)

`render` receives the decoration's projected size in pixels. A renderer can lower its culling threshold by overriding `cullBelowProjectedPixelSize()` (return `0.0` to never be culled for size) and then scale up decorations that would be smaller than a pixel, so they still show up as a dot at long range. Really Fast Paintings and Camerapture both do this, capped at 16x.

```java
public class MyCustomRenderer implements DecorationClientRenderer<MyCustomData> {
    @Override
    public DecorationType<MyCustomData> type() { return MyCustomProvider.TYPE; }

    @Override
    public double cullBelowProjectedPixelSize() {
        return 0.01;
    }

    @Override
    public void render(
        DecorationRecord record,
        MyCustomData data,
        Camera camera,
        PoseStack poseStack,
        SubmitNodeCollector submitNodeCollector,
        ProjectionMetrics metrics,
        double projectedPixelSize
    ) {
        BlockPos anchor = record.pos();
        Vec3 camPos = camera.position();

        poseStack.pushPose();
        poseStack.translate(anchor.getX() - camPos.x, anchor.getY() - camPos.y, anchor.getZ() - camPos.z);
        poseStack.translate(0.5, 0.5, 0.5);

        // Keep sub-pixel decorations at about one pixel on screen.
        if (projectedPixelSize > 0 && projectedPixelSize < 1.0) {
            double visualScale = Math.min(16.0, 1.0 / projectedPixelSize);
            poseStack.scale((float) visualScale, (float) visualScale, 1.0F);
            // Optional: TelemetryMetrics.clientFarLodScaledRenders++ feeds "Far-LOD Scaled" in /ddc stats.
            // TelemetryMetrics is internal, not part of the API.
        }

        RenderType renderType = RenderTypes.entityCutout(data.texture());
        submitNodeCollector.submitCustomGeometry(poseStack, renderType, (pose, buffer) -> {
            // emit vertices
        });

        poseStack.popPose();
    }
}
```

### Registration

```java
// In your common/server mod initializer
DecorationRegistry.registerProvider(new MyCustomProvider());

// In your client mod initializer
ClientDecorationRegistry.registerRenderer(new MyCustomRenderer());
```

## Building from source

Check out the branch for the Minecraft version you want, then build:

```bash
git clone https://github.com/justbecauseph/distant-decorations.git
cd distant-decorations
git checkout 26.4.1   # or 26.4, 26.3, 26.2
./gradlew build
```

The jar ends up in `build/libs/`.

Other tasks:

```bash
# Timing benchmarks, which the normal test run skips
./gradlew benchmark

# Server GameTests, including Chunky's async chunk callback (26.3, 26.4, and 26.4.1 branches)
./gradlew runGameTest -PenableChunkyGameTest=true

# Client with Sodium and Spark loaded, for profiling (the 26.2 branch also loads Voxy)
./gradlew runIntegrationClient -PenableBenchmarkMods=true
```

## License

[Mozilla Public License 2.0](LICENSE.md)
