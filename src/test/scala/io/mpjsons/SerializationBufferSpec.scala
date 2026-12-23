package io.mpjsons

import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

class SerializationBufferSpec extends AnyFlatSpec with Matchers {
  "Serialization buffers" must "keep results independent across varying sizes, failures and exact fits" in {
    val writer = new MPJsons().buildStaticSerializer[FieldReadersSpec.PrivateBean]
    val bean = new FieldReadersSpec.PrivateBean
    val original = writer.serialize(bean)
    val builder = writer.serializeToStringBuilder(bean)
    val bytes = List.fill(4)(writer.serializeToBytes(bean))
    val buffer = writer.serializeToByteBuffer(bean)
    bean.text = "x" * 8192
    intercept[JsonTooLargeException] { writer.serialize(bean, 64) }
    intercept[JsonTooLargeException] { writer.serializeToBytes(bean, 64) }
    val large = writer.serialize(bean).getBytes(UTF_8)
    val repeated = List.fill(4)(writer.serializeToBytes(bean))
    bean.text = "y" * 8192
    writer.serializeToBytes(bean) mustBe writer.serialize(bean).getBytes(UTF_8)
    repeated.foreach(_ mustBe large)
    bean.text = "z"
    writer.serializeToBytes(bean) mustBe writer.serialize(bean).getBytes(UTF_8)
    bytes.foreach(_ mustBe original.getBytes(UTF_8))
    builder.toString mustBe original
    UTF_8.decode(buffer).toString mustBe original
  }

  it must "isolate nested calls from a custom converter" in {
    val json = new MPJsons()
    val converter = new StaticSerializer[String](new JsonTypeSerializer[String] {
      override def serialize(value: String, builder: StringBuilder): Unit = {
        builder.append('[')
        builder.append(json.serialize(value))
        builder.append(',')
        builder.append(new String(json.serializeToBytes(value), UTF_8))
        builder.append(']')
      }
    })
    for (value <- List("first", "second", "third")) {
      val expected = s"""["$value","$value"]"""
      converter.serialize(value) mustBe expected
      converter.serializeToBytes(value) mustBe expected.getBytes(UTF_8)
    }
  }
}
