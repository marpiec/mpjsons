package io.mpjsons

import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

object SerializationBufferSpec {
  case class Tagged(text: String, @omitEmpty tags: Array[String])
  case class Text(text: String)
}

class SerializationBufferSpec extends AnyFlatSpec with Matchers {
  import SerializationBufferSpec._

  /** Bytes allocated on this thread by one `call`, averaged after a few calls that settle the size hints. */
  private def allocated(call: => Any): Long = {
    val threads = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    val calls = 20
    for (_ <- 1 to calls) call
    val before = threads.getThreadAllocatedBytes(Thread.currentThread.threadId)
    for (_ <- 1 to calls) call
    (threads.getThreadAllocatedBytes(Thread.currentThread.threadId) - before) / calls
  }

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

  it must "not regrow an exactly sized array for a trailing @omitEmpty field that is taken back" in {
    for (length <- List(100000, 400000)) { // below and above the size that is kept per thread
      val writer = new MPJsons().buildStaticSerializer[Tagged]
      val value = Tagged("x" * length, Array.empty[String])
      val expected = writer.serializeToStringBuilder(value).toString.getBytes(UTF_8)
      for (_ <- 1 to 5) writer.serializeToBytes(value) mustBe expected
      withClue(s"$length characters: ") {
        allocated(writer.serializeToBytes(value)) must be < (expected.length * 2.2).toLong
      }
    }
  }

  it must "size the buffer for a large output although a small one was written just before" in {
    val json = new MPJsons()
    val small = json.buildStaticSerializer[Text]
    val large = json.buildStaticSerializer[Text]
    // two sizes, so that the array size is never predicted exactly
    val texts = Array(Text("x" * 500000), Text("x" * 500001))
    var index = 0
    def next(): Text = {
      index ^= 1
      texts(index)
    }
    val limit = (500000 * 2.2).toLong // the buffer and the result
    allocated { small.serialize(Text("a")); large.serialize(next()) } must be < limit
    allocated { small.serializeToBytes(Text("a")); large.serializeToBytes(next()) } must be < limit
    large.serialize(texts(0)) mustBe "{\"text\":\"" + texts(0).text + "\"}"
    small.serialize(Text("a")) mustBe """{"text":"a"}"""
    new String(large.serializeToBytes(texts(1)), UTF_8) mustBe "{\"text\":\"" + texts(1).text + "\"}"
    new String(small.serializeToBytes(Text("a")), UTF_8) mustBe """{"text":"a"}"""
  }
}
