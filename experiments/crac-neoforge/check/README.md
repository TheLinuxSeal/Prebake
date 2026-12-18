`TestMove.java` runs the prototype's bake-time changes on a Minecraft client outside the game: the constructor move
(the constructor's calls are printed in their new order) and the rewrite of the window's OpenGL version hints. Both
results are checked with ASM's verifier.

```sh
L=<a client's libraries folder>
ASM=$(ls $L/org/ow2/asm/*/*/*.jar | tr '\n' ':')
javac --release 21 -proc:none -cp "$ASM" -d /tmp/movecheck ../mod/src/prebake/crac/neo/ConstructorMove.java \
  ../mod/src/prebake/crac/neo/WindowHints.java prebake/crac/neo/WindowHintsCheck.java TestMove.java
java -cp "/tmp/movecheck:$ASM" TestMove <jar with the patched Minecraft class> <all other jars...>
```

The first jar that holds a class is used, so put NeoForge's patched client jar first.
