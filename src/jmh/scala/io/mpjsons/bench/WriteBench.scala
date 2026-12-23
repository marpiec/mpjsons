package io.mpjsons.bench

import java.math.BigInteger
import org.openjdk.jmh.annotations._

@State(Scope.Thread)
class WriteBench {
  private val json = new io.mpjsons.MPJsons()
  private val ids = Array.tabulate(1024)(i => BigInteger.valueOf(10000000000L + i))
  private val integers = json.buildStaticSerializer[Array[BigInteger]]
  private val user = json.buildStaticSerializer[User]
  private val orders = json.buildStaticSerializer[Orders]
  private val strings = json.buildStaticSerializer[String]
  private val payload = "abcdefgh" * 131072
  private val sink = java.io.OutputStream.nullOutputStream()

  @Benchmark def integerText(): String = integers.serialize(ids)
  @Benchmark def integerBytes(): Array[Byte] = integers.serializeToBytes(ids)
  @Benchmark def userBytes(): Array[Byte] = user.serializeToBytes(Data.smallUser)
  @Benchmark def orderBytes(): Array[Byte] = orders.serializeToBytes(Data.orders)
  @Benchmark def streamText(): Unit = strings.serializeToStream(payload, sink)
}
