package io.mpjsons.bench

import org.openjdk.jmh.annotations._

@State(Scope.Thread)
class BeanWriteBench {
  private val json = new io.mpjsons.MPJsons()
  private val user = json.buildStaticSerializer[User]
  private val orders = json.buildStaticSerializer[Orders]
  private val bean = json.buildStaticSerializer[SimpleBean]
  private val users = Data.orders.orders.map(_.customer).toArray
  private var index = 0

  private def nextUser(): User = {
    index = if (index + 1 == users.length) 0 else index + 1
    users(index)
  }

  @Benchmark def fixed(): String = user.serialize(Data.smallUser)
  @Benchmark def varying(): String = user.serialize(nextUser())
  @Benchmark def viaApi(): String = json.serialize(nextUser())
  @Benchmark def varyingBytes(): Array[Byte] = user.serializeToBytes(nextUser())
  @Benchmark def nested(): String = bean.serialize(Data.simpleBean)
  @Benchmark def batch(): String = orders.serialize(Data.orders)
  @Benchmark def batchBytes(): Array[Byte] = orders.serializeToBytes(Data.orders)
}
