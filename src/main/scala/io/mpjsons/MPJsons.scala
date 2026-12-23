package io.mpjsons

import io.mpjsons.impl.serializer.{BeanSerializer, OutputLimit, Utf8Output, Utf8Writer}
import io.mpjsons.impl.special.TypeNames
import io.mpjsons.impl.special.TypedConverter.{TypedDeserializer, TypedSerializer}
import io.mpjsons.impl.util.{Context, NullValues, TypesUtil}
import io.mpjsons.impl.{DeserializerFactory, JsonInnerException, SerializerFactory, StringIterator}

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import scala.annotation.StaticAnnotation
import scala.reflect.runtime.universe._


private object ErrorMessageFormatter {

  private final val trimmingSize = 40

  /**
   * Describes a deserialization failure with only a short window of the input around the failing position, so the
   * message stays small and does not copy whole (possibly sensitive) payloads into logs.
   */
  def formatDeserializationError(json: String, jsonIterator: StringIterator, e: RuntimeException, tpe: Type): String = {
    val input = jsonIterator.stringValue
    val position = Math.min(Math.max(jsonIterator.nextIndex - 1, 0), input.length)
    val start = Math.max(0, position - trimmingSize)
    val end = Math.min(input.length, position + trimmingSize)
    val prefix = if (start > 0) "..." else ""
    val suffix = if (end < input.length) "..." else ""
    val window = printable(input.substring(start, end))
    val caret = " " * (prefix.length + position - start) + "^"
    // explicit '\n': a multi-line literal would take the line endings of the checked-out source (CRLF on Windows)
    "Problem deserializing: " + tpe + "\n" +
      "Problem: " + e.toString + "\n" +
      "At position " + position + " of " + input.length + ":\n" +
      prefix + window + suffix + "\n" +
      caret
  }

  /**
   * Input nested deeper than the stack allows (without `MPJsonsConfig.maxDepth`) is reported like any other
   * malformed input instead of letting a StackOverflowError escape.
   */
  def tooDeep(jsonIterator: StringIterator, e: StackOverflowError, tpe: Type): JsonInnerException = {
    val cause = new IllegalArgumentException("JSON nesting is too deep for the thread stack; set MPJsonsConfig(maxDepth = ...) to limit it", e)
    new JsonInnerException(formatDeserializationError(jsonIterator.stringValue, jsonIterator, cause, tpe), cause)
  }

  /** Keeps the window on one line so the caret lines up. */
  private def printable(text: String): String = {
    text.map(c => if (c < ' ') ' ' else c)
  }
}

/**
 * Remembers the length of the last output produced for one type, so the next output buffer can be
 * allocated at the right size instead of growing from the default capacity in several steps.
 * Races between threads only make the hint slightly stale, which is harmless.
 */
private[mpjsons] final class OutputSizeHint {
  @volatile private var length: Int = 64

  // Margin: StringBuilder.append(double) reserves 24 chars up front (JDK 19+), so a trailing number must not overflow.
  // Never larger than the output may become.
  def newBuilder(maxBytes: Int): StringBuilder = new StringBuilder(builderCapacity(maxBytes))

  private def builderCapacity(maxBytes: Int): Int = Math.min(length + 32, maxBytes)

  def update(builder: StringBuilder): Unit = {
    // Written only when it changes: the hint is shared between threads
    if (length != builder.length) length = builder.length
  }

  // Check out the buffer before calling converters: a nested serialize must get its own builder.
  def render[T](obj: T, serializer: JsonTypeSerializer[T], maxBytes: Int, what: Any): String = {
    val path = BeanSerializer.currentPath.get()
    val cached = path.textBuffer
    path.textBuffer = null
    // A builder kept from smaller outputs would have to grow in several steps: allocate the expected size instead
    val builder = if (cached == null || cached.capacity < builderCapacity(maxBytes)) newBuilder(maxBytes) else cached
    OutputLimit.within(maxBytes, what) {
      serializer.serialize(obj, builder)
      builder.length
    }
    update(builder)
    val result = builder.toString()
    if (builder.capacity <= OutputLimit.MaxCachedCapacity) {
      builder.setLength(0)
      path.textBuffer = builder
    } else if (builder ne cached) {
      path.textBuffer = cached // unused and still empty: keep it for the next small output
    }
    result
  }

  @volatile private var byteLength: Int = 64

  // Only predict an exact array size after two equal outputs. Variable lengths benefit from spare capacity.
  @volatile private var stable = false

  // Set when an exactly sized array was too small for an output of the predicted size: the serializer needs room for
  // bytes that it takes back (an empty @omitEmpty value), so exact arrays would be outgrown on every call.
  @volatile private var needsSpareCapacity = false

  def newByteArrayOutput(maxBytes: Int): Utf8Output = {
    // For small records copying the result is cheap and avoids reallocating on a bad prediction.
    val exact = byteLength >= 1024 && stable && !needsSpareCapacity
    val capacity = if (exact) byteLength else byteLength + 32
    Utf8Output.forArray(Math.min(capacity, maxBytes), maxBytes, exact)
  }

  def newUtf8Output(maxBytes: Int): Utf8Output = new Utf8Output(Math.min(byteLength + 32, maxBytes), maxBytes)

  /** Output that writes to `stream` in chunks of about `chunkSize` bytes. */
  def newStreamOutput(maxBytes: Int, stream: OutputStream, chunkSize: Int): Utf8Output = {
    require(chunkSize > 0, "chunkBytes must be positive, was " + chunkSize)
    new Utf8Output(Math.min(Math.min(byteLength + 32, chunkSize), maxBytes), maxBytes, stream, chunkSize)
  }

  def update(out: Utf8Output): Unit = {
    if (out.outgrewExactArray) needsSpareCapacity = true
    if (byteLength != out.size) {
      stable = false
      byteLength = out.size
    } else if (!stable) stable = true
  }
}

/**
 * Serializer for a single type.
 */
class StaticSerializer[T](private val innerSerializer: JsonTypeSerializer[T], config: MPJsonsConfig) {

  def this(innerSerializer: JsonTypeSerializer[T]) = this(innerSerializer, MPJsonsConfig())

  private val sizeHint = new OutputSizeHint

  /**
   * Takes an object and returns a String containing JSON representation of that object.
   */
  def serialize(obj: T): String = serialize(obj, config.maxOutputBytes)

  /** `serialize(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serialize(obj: T, maxBytes: Int): String = {
    if (obj == null || getClass != classOf[StaticSerializer[_]]) serializeToStringBuilder(obj, maxBytes).toString()
    else sizeHint.render(obj, innerSerializer, maxBytes, obj.getClass.getName)
  }

  /**
   * Takes an object and a StringBuilder and puts JSON representation of that object into the Builder.
   * Useful when StringBuilder can be used without converting it to a String
   * which requires copying of underlying char array.
   */
  def serializeToStringBuilder(obj: T): StringBuilder = serializeToStringBuilder(obj, config.maxOutputBytes)

  /** `serializeToStringBuilder(obj)` allowing at most `maxBytes` bytes. */
  def serializeToStringBuilder(obj: T, maxBytes: Int): StringBuilder = {
    val json = sizeHint.newBuilder(maxBytes)
    OutputLimit.within(maxBytes, if (obj == null) "null" else obj.getClass.getName) {
      if (obj == null) NullValues.writeNull(json, config.nullPolicy != NullPolicy.Fail, "the top-level value") else innerSerializer.serialize(obj, json)
      json.length
    }
    sizeHint.update(json)
    json
  }

  private val utf8Writer: Utf8Writer[T] = Utf8Writer.of(innerSerializer)

  /**
   * Takes an object and returns JSON representation of that object encoded in UTF-8: the same bytes as
   * `serialize(obj).getBytes(UTF_8)`, written without building the String first.
   */
  def serializeToBytes(obj: T): Array[Byte] = serializeToBytes(obj, config.maxOutputBytes)

  /** `serializeToBytes(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToBytes(obj: T, maxBytes: Int): Array[Byte] = {
    if (obj == null) {
      serialize(obj, maxBytes).getBytes(StandardCharsets.UTF_8)
    } else {
      writeUtf8(obj, sizeHint.newByteArrayOutput(maxBytes), maxBytes).takeBytes()
    }
  }

  /**
   * The bytes of `serializeToBytes(obj)` without the final copy: a ByteBuffer wrapping the array they were written
   * into, positioned at 0 with the output's length as its limit (the array is usually larger).
   */
  def serializeToByteBuffer(obj: T): ByteBuffer = serializeToByteBuffer(obj, config.maxOutputBytes)

  /** `serializeToByteBuffer(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToByteBuffer(obj: T, maxBytes: Int): ByteBuffer = {
    if (obj == null) {
      ByteBuffer.wrap(serializeToBytes(obj, maxBytes))
    } else {
      writeUtf8(obj, sizeHint.newUtf8Output(maxBytes), maxBytes).toByteBuffer
    }
  }

  /**
   * Writes the bytes of `serializeToBytes(obj)` to `stream` while they are produced, in chunks of
   * `MPJsonsConfig.streamChunkBytes` (32 KiB by default), so memory use does not grow with the size of the output; then
   * flushes `stream` (it is not closed). If serialization fails (an exception from a serializer or the output limit),
   * the chunks already written stay written.
   */
  def serializeToStream(obj: T, stream: OutputStream): Unit =
    serializeToStream(obj, stream, config.maxOutputBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, stream)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToStream(obj: T, stream: OutputStream, maxBytes: Int): Unit =
    serializeToStream(obj, stream, maxBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, stream, maxBytes)` in chunks of `chunkBytes` instead of `MPJsonsConfig.streamChunkBytes`. */
  def serializeToStream(obj: T, stream: OutputStream, maxBytes: Int, chunkBytes: Int): Unit = {
    if (obj == null) {
      stream.write(serializeToBytes(obj, maxBytes))
      stream.flush()
    } else {
      writeUtf8(obj, sizeHint.newStreamOutput(maxBytes, stream, chunkBytes), maxBytes).finish()
    }
  }

  private def writeUtf8(obj: T, out: Utf8Output, maxBytes: Int): Utf8Output = {
    OutputLimit.within(maxBytes, obj.getClass.getName) {
      utf8Writer.writeUtf8(obj, out)
      out.size
    }
    sizeHint.update(out)
    out
  }
}

/**
 * Deserializer for a single type.
 */
class StaticDeserializer[T](private val innerDeserializer: JsonTypeDeserializer[T], tpe: Type, config: MPJsonsConfig) {

  def this(innerDeserializer: JsonTypeDeserializer[T], tpe: Type) = this(innerDeserializer, tpe, MPJsonsConfig())

  /**
   * Takes a String containing JSON representation of objects and returns an instance of given object.
   */
  def deserialize(json: String): T = {
    val jsonIterator = new StringIterator(json, config.strict)
    try {
      val result = if (jsonIterator.tryConsumeNull()) NullValues.forType(tpe, config).get().asInstanceOf[T] else innerDeserializer.deserialize(jsonIterator)
      jsonIterator.expectEnd()
      result
    } catch {
      case e: RuntimeException =>
        throw new JsonInnerException(ErrorMessageFormatter.formatDeserializationError(json, jsonIterator, e, tpe), e)
      case e: StackOverflowError =>
        throw ErrorMessageFormatter.tooDeep(jsonIterator, e, tpe)
    }
  }

}

/**
  * Allows a bean field to be null: omitted on write instead of failing, accepted on read. Works on case class
  * parameters, vals and vars, and on a member of a trait or superclass, for the field implementing it.
  */
final class nullable extends StaticAnnotation

/**
 * Main class of json serialization library.
 * @author Marcin Pieciukiewicz
 */
class MPJsons(val config: MPJsonsConfig) {

  /** Backward compatible constructor; `ignoreNullFields = true` is the same as `NullPolicy.Omit`. */
  def this(ignoreNonExistingFields: Boolean = false, ignoreNullFields: Boolean = false, nullPolicy: NullPolicy = NullPolicy.Fail) =
    this(MPJsonsConfig(ignoreNonExistingFields = ignoreNonExistingFields, nullPolicy = if (ignoreNullFields) NullPolicy.Omit else nullPolicy))

  private val deserializerFactory = new DeserializerFactory(config)
  private val serializerFactory = new SerializerFactory(config)

  private val extractTypeFromNameCache = new ConcurrentHashMap[String, Type]()
  private val outputSizeHints = new ConcurrentHashMap[Type, OutputSizeHint]()

  private val nothingTypeTag = typeTag[Nothing]

  private val rootContext = Context(List.empty, Map.empty)

  // Scala 2.13 (since 2.13.7) returns the same TypeTag for every materialisation at a call site (cached per
  // TypeCreator class in the runtime mirror), so `tag.tpe` is computed once; a cache here would only add a lookup.
  private def extractType[T](tag: TypeTag[T]): Type = tag.tpe

  // Per-call paths test the resolved type: comparing tags (`tag == nothingTypeTag`) compares mirrors and types.
  private def isNothing(tpe: Type): Boolean = tpe.typeSymbol == definitions.NothingClass

  private def extractTypeFromName[T](typeName: String): Type = {
    val cached = extractTypeFromNameCache.get(typeName)
    if (cached != null) {
      cached
    } else {
      val tpe = TypesUtil.getTypeFromClass(Class.forName(typeName))
      extractTypeFromNameCache.putIfAbsent(typeName, tpe)
      tpe
    }
  }

  private def outputSizeHint(tpe: Type): OutputSizeHint = {
    val cached = outputSizeHints.get(tpe)
    if (cached != null) {
      cached
    } else {
      val hint = new OutputSizeHint
      val previous = outputSizeHints.putIfAbsent(tpe, hint)
      if (previous == null) hint else previous
    }
  }

  /**
   * Creates object from gives json String, based on a declared type.
   */
  def deserialize[T](json: String)(implicit tag: TypeTag[T]): T = {
    val tpe = extractType(tag)
    if (isNothing(tpe)) {
      throw new IllegalArgumentException("Type for object deserialization was not specified, or was Nothing. Please specify object type.")
    } else {
      deserialize(json, tpe)
    }
  }

  /**
   * Creates object from gives json String, based on a passed type.
   */
  def deserialize[T](json: String, tpe: Type): T = {
    val jsonIterator = new StringIterator(json, config.strict)
    deserialize(jsonIterator, tpe)
  }

  /**
    * Creates object from gives json String, based on a passed type.
    */
  def deserialize[T](jsonIterator: StringIterator, tpe: Type): T = {
    try {
      val result = if (jsonIterator.tryConsumeNull()) {
        NullValues.forType(tpe, config).get().asInstanceOf[T]
      } else {
        deserializerFactory.getDeserializer(tpe, rootContext).deserialize(jsonIterator)
      }
      jsonIterator.expectEnd()
      result
    } catch {
      case e: RuntimeException =>
        throw new JsonInnerException(ErrorMessageFormatter.formatDeserializationError(jsonIterator.stringValue, jsonIterator, e, tpe), e)
      case e: StackOverflowError =>
        throw ErrorMessageFormatter.tooDeep(jsonIterator, e, tpe)
    }
  }

  /**
   * Creates object from gives json String, based on a passed type name (class name).
   */
  def deserialize[T](json: String, typeName: String): T = {
    deserialize(json, extractTypeFromName(typeName))
  }


  /**
   * Creates a specialized deserializer for a declared type.
   */
  def buildStaticDeserializer[T](implicit tag: TypeTag[T]): StaticDeserializer[T] = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for object deserialization was not specified, or was Nothing. Please specify object type.")
    } else {
      buildStaticDeserializer(typeTag[T].tpe)
    }
  }

  /**
   * Creates a specialized deserializer for a passed type.
   */
  def buildStaticDeserializer[T](tpe: Type): StaticDeserializer[T] = {
    new StaticDeserializer[T](deserializerFactory.getDeserializer[T](tpe, Context(List.empty, Map.empty)), tpe, config)
  }

  /**
   * Creates a specialized deserializer for a passed type name (class name).
   */
  def buildStaticDeserializer[T](typeName: String): StaticDeserializer[T] = {
    buildStaticDeserializer(extractTypeFromName(typeName))
  }

  /**
   * Creates a String containing JSON representation of given object.
   * @param obj object to serialize
   * @return JSON representation of given object
   */
  def serialize[T](obj: T)(implicit tag: TypeTag[T]): String = serialize(obj, config.maxOutputBytes)

  /** `serialize(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serialize[T](obj: T, maxBytes: Int)(implicit tag: TypeTag[T]): String = {
    val tpe = extractType(tag)
    if (isNothing(tpe)) {
      throw new IllegalArgumentException("Type for object serialization was not specified, or was Nothing. Please specify object type.")
    } else {
      serialize(obj, tpe, maxBytes)
    }
  }

  /**
   * Creates a String containing JSON representation of given object based on the given type
   * @param obj object to serialize
   * @param tpe type of object to serialize
   * @return JSON representation of given object
   */
  def serialize[T](obj: T, tpe: Type): String = serialize(obj, tpe, config.maxOutputBytes)

  /** `serialize(obj, tpe)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serialize[T](obj: T, tpe: Type, maxBytes: Int): String = {
    if (obj == null) {
      if (config.nullPolicy == NullPolicy.Fail) {
        throw new IllegalArgumentException("Null value is not allowed as the top-level value (NullPolicy.Fail); use NullPolicy.Omit or WriteNull to allow nulls")
      }
      "null"
    } else {
      val hint = outputSizeHint(tpe)
      hint.render(obj, serializerFactory.getSerializer[T](tpe, rootContext), maxBytes, tpe)
    }
  }

  /**
   * Creates a String containing JSON representation of given object based on the given type name (class name)
   * @param obj object to serialize
   * @param typeName type name (class name) of object to serialize
   * @return JSON representation of given object
   */
  def serialize[T](obj: T, typeName: String): String = serialize(obj, extractTypeFromName(typeName), config.maxOutputBytes)

  /** `serialize(obj, typeName)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serialize[T](obj: T, typeName: String, maxBytes: Int): String = serialize(obj, extractTypeFromName(typeName), maxBytes)

  /**
   * Creates JSON representation of given object encoded in UTF-8: the same bytes as
   * `serialize(obj).getBytes(UTF_8)`, written without building the String first.
   * @param obj object to serialize
   * @return JSON representation of given object as UTF-8 bytes
   */
  def serializeToBytes[T](obj: T)(implicit tag: TypeTag[T]): Array[Byte] = serializeToBytes(obj, config.maxOutputBytes)

  /** `serializeToBytes(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToBytes[T](obj: T, maxBytes: Int)(implicit tag: TypeTag[T]): Array[Byte] = {
    val tpe = extractType(tag)
    if (isNothing(tpe)) {
      throw new IllegalArgumentException("Type for object serialization was not specified, or was Nothing. Please specify object type.")
    } else {
      serializeToBytes(obj, tpe, maxBytes)
    }
  }

  /**
   * Creates JSON representation of given object based on the given type, encoded in UTF-8.
   * @param obj object to serialize
   * @param tpe type of object to serialize
   * @return JSON representation of given object as UTF-8 bytes
   */
  def serializeToBytes[T](obj: T, tpe: Type): Array[Byte] = serializeToBytes(obj, tpe, config.maxOutputBytes)

  /** `serializeToBytes(obj, tpe)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToBytes[T](obj: T, tpe: Type, maxBytes: Int): Array[Byte] = {
    if (obj == null) {
      serialize(obj, tpe, maxBytes).getBytes(StandardCharsets.UTF_8)
    } else {
      val hint = outputSizeHint(tpe)
      writeUtf8(obj, tpe, hint, hint.newByteArrayOutput(maxBytes), maxBytes).takeBytes()
    }
  }

  private def writeUtf8[T](obj: T, tpe: Type, hint: OutputSizeHint, out: Utf8Output, maxBytes: Int): Utf8Output = {
    OutputLimit.within(maxBytes, tpe) {
      Utf8Writer.of(serializerFactory.getSerializer[T](tpe, rootContext)).writeUtf8(obj, out)
      out.size
    }
    hint.update(out)
    out
  }

  /**
   * Creates JSON representation of given object based on the given type name (class name), encoded in UTF-8.
   * @param obj object to serialize
   * @param typeName type name (class name) of object to serialize
   * @return JSON representation of given object as UTF-8 bytes
   */
  def serializeToBytes[T](obj: T, typeName: String): Array[Byte] =
    serializeToBytes(obj, extractTypeFromName(typeName), config.maxOutputBytes)

  /** `serializeToBytes(obj, typeName)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToBytes[T](obj: T, typeName: String, maxBytes: Int): Array[Byte] =
    serializeToBytes(obj, extractTypeFromName(typeName), maxBytes)

  /**
   * The bytes of `serializeToBytes(obj)` without the final copy: a ByteBuffer wrapping the array they were written
   * into, positioned at 0 with the output's length as its limit (the array is usually larger).
   */
  def serializeToByteBuffer[T](obj: T)(implicit tag: TypeTag[T]): ByteBuffer = serializeToByteBuffer(obj, config.maxOutputBytes)

  /** `serializeToByteBuffer(obj)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToByteBuffer[T](obj: T, maxBytes: Int)(implicit tag: TypeTag[T]): ByteBuffer =
    serializeToByteBuffer(obj, typeToSerialize(tag), maxBytes)

  /** `serializeToByteBuffer(obj)` for the given type. */
  def serializeToByteBuffer[T](obj: T, tpe: Type): ByteBuffer = serializeToByteBuffer(obj, tpe, config.maxOutputBytes)

  /** `serializeToByteBuffer(obj, tpe)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToByteBuffer[T](obj: T, tpe: Type, maxBytes: Int): ByteBuffer = {
    if (obj == null) {
      ByteBuffer.wrap(serializeToBytes(obj, tpe, maxBytes))
    } else {
      val hint = outputSizeHint(tpe)
      writeUtf8(obj, tpe, hint, hint.newUtf8Output(maxBytes), maxBytes).toByteBuffer
    }
  }

  /** `serializeToByteBuffer(obj)` for the given type name (class name). */
  def serializeToByteBuffer[T](obj: T, typeName: String): ByteBuffer =
    serializeToByteBuffer(obj, extractTypeFromName(typeName), config.maxOutputBytes)

  /** `serializeToByteBuffer(obj, typeName)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToByteBuffer[T](obj: T, typeName: String, maxBytes: Int): ByteBuffer =
    serializeToByteBuffer(obj, extractTypeFromName(typeName), maxBytes)

  /**
   * Writes the bytes of `serializeToBytes(obj)` to `stream` while they are produced, in chunks of
   * `MPJsonsConfig.streamChunkBytes` (32 KiB by default), so memory use does not grow with the size of the output; then
   * flushes `stream` (it is not closed). If serialization fails (an exception from a serializer or the output limit),
   * the chunks already written stay written.
   */
  def serializeToStream[T](obj: T, stream: OutputStream)(implicit tag: TypeTag[T]): Unit =
    serializeToStream(obj, stream, config.maxOutputBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, stream)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToStream[T](obj: T, stream: OutputStream, maxBytes: Int)(implicit tag: TypeTag[T]): Unit =
    serializeToStream(obj, stream, maxBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, stream, maxBytes)` in chunks of `chunkBytes` instead of `MPJsonsConfig.streamChunkBytes`. */
  def serializeToStream[T](obj: T, stream: OutputStream, maxBytes: Int, chunkBytes: Int)(implicit tag: TypeTag[T]): Unit =
    serializeToStream(obj, typeToSerialize(tag), stream, maxBytes, chunkBytes)

  /** `serializeToStream(obj, stream)` for the given type. */
  def serializeToStream[T](obj: T, tpe: Type, stream: OutputStream): Unit =
    serializeToStream(obj, tpe, stream, config.maxOutputBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, tpe, stream)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToStream[T](obj: T, tpe: Type, stream: OutputStream, maxBytes: Int): Unit =
    serializeToStream(obj, tpe, stream, maxBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, tpe, stream, maxBytes)` in chunks of `chunkBytes` instead of `MPJsonsConfig.streamChunkBytes`. */
  def serializeToStream[T](obj: T, tpe: Type, stream: OutputStream, maxBytes: Int, chunkBytes: Int): Unit = {
    if (obj == null) {
      stream.write(serializeToBytes(obj, tpe, maxBytes))
      stream.flush()
    } else {
      val hint = outputSizeHint(tpe)
      writeUtf8(obj, tpe, hint, hint.newStreamOutput(maxBytes, stream, chunkBytes), maxBytes).finish()
    }
  }

  /** `serializeToStream(obj, stream)` for the given type name (class name). */
  def serializeToStream[T](obj: T, typeName: String, stream: OutputStream): Unit =
    serializeToStream(obj, extractTypeFromName(typeName), stream, config.maxOutputBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, typeName, stream)` allowing at most `maxBytes` bytes instead of `MPJsonsConfig.maxOutputBytes`. */
  def serializeToStream[T](obj: T, typeName: String, stream: OutputStream, maxBytes: Int): Unit =
    serializeToStream(obj, extractTypeFromName(typeName), stream, maxBytes, config.streamChunkBytes)

  /** `serializeToStream(obj, typeName, stream, maxBytes)` in chunks of `chunkBytes` instead of `MPJsonsConfig.streamChunkBytes`. */
  def serializeToStream[T](obj: T, typeName: String, stream: OutputStream, maxBytes: Int, chunkBytes: Int): Unit =
    serializeToStream(obj, extractTypeFromName(typeName), stream, maxBytes, chunkBytes)

  private def typeToSerialize[T](tag: TypeTag[T]): Type = {
    val tpe = extractType(tag)
    if (isNothing(tpe)) {
      throw new IllegalArgumentException("Type for object serialization was not specified, or was Nothing. Please specify object type.")
    }
    tpe
  }

  /**
   * Creates a specialized serializer for a passed type name (class name).
   */
  def buildStaticSerializer[T](implicit tag: TypeTag[T]): StaticSerializer[T] = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for object serialization was not specified, or was Nothing. Please specify object type.")
    } else {
      buildStaticSerializer(tag.tpe)
    }
  }

  /**
   * Creates a specialized serializer for a passed type name (class name).
   */
  def buildStaticSerializer[T](tpe: Type): StaticSerializer[T] = {
    new StaticSerializer[T](serializerFactory.getSerializer[T](tpe, Context(List.empty, Map.empty)), config)
  }

  /**
   * Creates a specialized serializer for a passed type name (class name).
   */
  def buildStaticSerializer[T](typeName: String): StaticSerializer[T] = {
    buildStaticSerializer(extractTypeFromName(typeName))
  }


  /**
   * Method to register custom json converter to support custom types of data.
   * @param serializer serializer that will be used to serialize given type
   * @param deserializer deserializer that will be used to serialize given type
   */
  def registerConverter[T: TypeTag](serializer: SerializerFactory => JsonTypeSerializer[T],
                                    deserializer: DeserializerFactory => JsonTypeDeserializer[T])(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for converter was not specified, or was Nothing. Please specify object type.")
    } else {
      serializerFactory.registerSerializer[T](extractType(tag), serializer)
      deserializerFactory.registerDeserializer[T](extractType(tag), deserializer)
    }
  }

  /**
   * Method to register custom json converter to support custom types of data _and_all_types_that_are_extending_it_.
   * @param serializer serializer that will be used to serialize and deserialize given type and its descendant
   * @param deserializer deserializer that will be used to serialize and deserialize given type and its descendant
   */
  def registerSuperclassConverter[T](serializer: SerializerFactory => JsonTypeSerializer[T],
                                     deserializer: DeserializerFactory => JsonTypeDeserializer[T])(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for converter was not specified, or was Nothing. Please specify object type.")
    } else {
      serializerFactory.registerSuperclassSerializer[T](extractType(tag), serializer)
      deserializerFactory.registerSuperclassDeserializer[T](extractType(tag), deserializer)
    }
  }

  /**
   * Method to register custom json converter to support custom types of data _and_all_types_that_are_extending_it_.
   * @param serializer serializer that will be used to serialize  given type and its descendant, it will handle any subtype of given type, eg. Something[T](value: T)
   */
  def registerSerializerForAnySubtype[T](serializer: SerializerFactory => JsonTypeSerializer[T])(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for converter was not specified, or was Nothing. Please specify object type.")
    } else {
      serializerFactory.registerSerializerAllSubTypes[T](extractType(tag), serializer)
    }
  }


  /** Builds the typed deserializer for a marked type: subtypes resolve via the sealed hierarchy or as siblings of the marked type. */
  private def typedDeserializerFor[T <: AnyRef](tpe: Type, readTable: Map[String, Class[_]], siblings: TypeNames.Siblings,
                                                deserializerFactory: DeserializerFactory): TypedDeserializer[T] = {
    val markedClass = TypesUtil.getClassFromType(tpe)
    new TypedDeserializer[T](TypeNames.binaryNamePrefix(markedClass), readTable, tpe.toString, markedClass, deserializerFactory, siblings)
  }

  /**
   * Method that allows to specify which type will have added type information to serialized json,
   * and which can be deserialized based on this specified type.
   */
  def markTypedClass[T <: AnyRef]()(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for typed class was not specified, or was Nothing. Please specify object type.")
    } else {
      val tpe = extractType(tag)
      val readTable = TypeNames.readTable(tpe.typeSymbol)
      val siblings = new TypeNames.Siblings(TypesUtil.getClassFromType(tpe))
      registerConverter[T](
        sf => new TypedSerializer[T](sf, readTable, tpe.toString, siblings),
        df => typedDeserializerFor[T](tpe, readTable, siblings, df))
    }
  }

  /**
    * Method that allows to specify which type will have added type information to serialized json,
    * and which can be deserialized based on this specified type.
    * This will make any subclass of given class typed.
    * Basically should not be used, it's here for backward compatibility.
    */
  def markTypedSuperClass[T <: AnyRef]()(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for typed class was not specified, or was Nothing. Please specify object type.")
    } else {
      val tpe = extractType(tag)
      val readTable = TypeNames.readTable(tpe.typeSymbol)
      val siblings = new TypeNames.Siblings(TypesUtil.getClassFromType(tpe))
      registerSuperclassConverter[T](
        sf => new TypedSerializer[T](sf, readTable, tpe.toString, siblings),
        df => typedDeserializerFor[T](tpe, readTable, siblings, df))
    }
  }


  /**
    * Method that allows object to be transformed after deserialization, e.g. to get rid of nulls for missing JSON properties.
    */
  def postDeserializationTransform[T](transform: T => T)(implicit tag: TypeTag[T]): Unit = {
    if (tag == nothingTypeTag) {
      throw new IllegalArgumentException("Type for typed class was not specified, or was Nothing. Please specify object type.")
    } else {
      val tpe = extractType(tag)
      deserializerFactory.registerPostTransform[T](extractType(tag), transform)
    }
  }

}
