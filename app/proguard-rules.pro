# Shrink unused code and resources without renaming classes, persisted worker names,
# or the frozen Kotlin package. Keep readable release stack traces too.
-dontobfuscate

# Sherpa JNI looks up its Kotlin configuration/result classes and fields by name.
# Its AAR has an empty consumer rules file. Preserve the complete binding contract,
# including classes referenced only from native code. Native libraries stay bundled.
-keep class com.k2fsa.sherpa.onnx.** { *; }

# LiteRT LM (on phone polishing) calls its Kotlin classes from native code by name, and its AAR ships no consumer rules.
# Conditional: while nothing in a release build references the engine wrapper, R8 drops the library and this keeps nothing.
# Once PR 5 wires the engine, the wrapper is live and the whole binding contract is kept.
-if class dev.sudharsana.babbleflow.LiteRtLocalPolish
-keep class com.google.ai.edge.litertlm.** { *; }
