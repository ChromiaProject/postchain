package net.postchain.common.reflection

import net.postchain.common.exception.ProgrammerMistake
import net.postchain.common.exception.UserMistake
import java.lang.reflect.Constructor

/**
 * Resolves a constructor matching the supplied constructor arguments from the classloader,
 * verifying assignability to [expectedType] BEFORE running class static initializers (`initialize = false`).
 *
 * @param className The fully qualified name of the class
 * @param expectedType The supertype or interface the loaded class must be assignable to
 * @param constructorArgs references to the types of the constructor arguments
 */
@Suppress("UNCHECKED_CAST")
fun <T> resolveConstructor(className: String, expectedType: Class<T>, vararg constructorArgs: Class<*>): Constructor<out T> {
    return try {
        val classLoader = Thread.currentThread().contextClassLoader ?: expectedType.classLoader
        val clazz = Class.forName(className, false, classLoader)
        if (!expectedType.isAssignableFrom(clazz)) {
            throw UserMistake("Configured class $className does not implement or extend ${expectedType.name}")
        }
        clazz.getConstructor(*constructorArgs) as Constructor<out T>
    } catch (e: ClassNotFoundException) {
        throw UserMistake("Configured class $className not found")
    } catch (e: NoSuchMethodException) {
        throw ProgrammerMistake("Constructor with arguments ${constructorArgs.map { it.typeName }} was not found in class $className")
    }
}

/**
 * Binary-compatibility shim preserving the pre-existing JVM signature
 * `ClassloaderKt.constructorOf(String, Class[])` for already-compiled downstream jars
 * (e.g. `postchain-chromia`) while still loading classes with `initialize = false`.
 */
@Deprecated(
    message = "Use inline reified constructorOf<T> or resolveConstructor(className, expectedType, ...)",
    level = DeprecationLevel.HIDDEN
)
@Suppress("UNCHECKED_CAST")
fun <T> constructorOf(className: String, vararg constructorArgs: Class<*>): Constructor<out T> {
    return resolveConstructor(className, Any::class.java, *constructorArgs) as Constructor<out T>
}
