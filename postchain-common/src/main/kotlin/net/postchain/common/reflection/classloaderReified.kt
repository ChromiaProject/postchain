package net.postchain.common.reflection

import java.lang.reflect.Constructor

/**
 * Gets a constructor matching the supplied constructor arguments from the global classloader,
 * verifying assignability to [T] before class initialization.
 *
 * @param className The fully qualified name of the class
 * @param constructorArgs references to the types of the constructor arguments
 */
inline fun <reified T> constructorOf(className: String, vararg constructorArgs: Class<*>): Constructor<out T> {
    return resolveConstructor(className, T::class.java, *constructorArgs)
}

/**
 * Creates a new instance via the default constructor from the global classloader,
 * verifying assignability to [T] before class initialization or constructor execution.
 *
 * @param className The fully qualified name of the class to construct
 */
inline fun <reified T> newInstanceOf(className: String): T {
    return resolveConstructor(className, T::class.java).newInstance()
}
