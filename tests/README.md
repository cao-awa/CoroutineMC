# Headless portal regression

Run with Java 25, Gradle (the version in `gradle/wrapper/gradle-wrapper.properties`
or a compatible installed version), and Python 3:

```sh
python3 tests/portal_regression.py --accept-eula
```

`--accept-eula` accepts the [Minecraft EULA](https://aka.ms/MinecraftEULA) for
this disposable test server. The script replaces `build/portal-regression`,
starts the `runPortalRegression` Loom task without a GUI, drives the server
over loopback RCON, and shuts it down. The console log, world, and any crash
report remain in that directory. No client or player login is needed.

The script waits for CoroutineMC's 200-tick settle window and places stationary
sentinels in separate chunks in both dimensions, so portal-travelling mobs run
in worker groups with `atomic_chunk_tick=true`. The portals occupy the same
chunk coordinates but different block positions in the two worlds. Air and
grass at the source world's destination coordinates make a wrongly shared
chunk snapshot observable. Travel goes through normal entity ticks and the
Nether portal code; the script never uses a teleport command.

It checks both directions through existing portals, automatic creation of a
missing exit, repeated travel by pigs and cows, and a serial control with
CoroutineMC disabled. Each trip must produce an entity with the expected tag
in the destination dimension. Server crashes, missing arrivals, missing portal
blocks, and unsuccessful shutdown produce a nonzero exit status.
