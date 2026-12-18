`TestMove.java` runs the prototype's constructor move on a Minecraft client class outside the game, checks the
result with ASM's verifier and prints the constructor's calls in their new order:

```sh
L=<a client's libraries folder>
ASM=$(ls $L/org/ow2/asm/*/*/*.jar | tr '\n' ':')
javac --release 21 -proc:none -cp "$ASM" -d /tmp/movecheck ../mod/src/prebake/crac/neo/ConstructorMove.java TestMove.java
java -cp "/tmp/movecheck:$ASM" TestMove <jar with the patched Minecraft class> <all other jars...>
```

The first jar that holds `net/minecraft/client/Minecraft.class` is used, so put NeoForge's patched client jar first.
