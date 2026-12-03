package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.fasterxml.jackson.databind.module.SimpleModule
import io.temporal.activity.ActivityCancellationType
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.activity.LocalActivityOptions
import io.temporal.common.RetryOptions
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.workflow.Async
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Promise
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration

// Workflows the tests run in the simulator. Their activities have no implementation: the simulator
// stands in for every one of them.

data class Item(val name: String = "", val cents: Long = 0)

data class Receipt(val item: String = "", val reference: String = "", val packedBy: String = "")

@ActivityInterface
interface Checks {
    fun check(name: String)
}

@ActivityInterface
interface Payments {
    fun charge(cents: Long): String
}

@ActivityInterface
interface Boxes {
    fun box(item: String): String
}

/** Checks an item, waits up to an hour to be approved, charges on another task queue and has a child on a third pack it. */
@WorkflowInterface
interface Shop {
    @WorkflowMethod
    fun buy(item: Item): Receipt

    @SignalMethod
    fun approve()
}

class ShopImpl : Shop {
    private val checks = Workflow.newLocalActivityStub(
        Checks::class.java,
        LocalActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(5))
            .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofMillis(200)).setMaximumAttempts(3).build())
            .build(),
    )
    private val payments = Workflow.newActivityStub(
        Payments::class.java,
        ActivityOptions.newBuilder().setTaskQueue("payments").setStartToCloseTimeout(Duration.ofMinutes(1)).build(),
    )
    private var approved = false

    override fun buy(item: Item): Receipt {
        checks.check(item.name)
        if (!Workflow.await(Duration.ofHours(1)) { approved }) {
            throw ApplicationFailure.newFailure("${item.name} was not approved", "NotApproved")
        }
        val reference = payments.charge(item.cents)
        val packer = Workflow.newChildWorkflowStub(
            Packer::class.java,
            ChildWorkflowOptions.newBuilder().setWorkflowId("pack-${item.name}").setTaskQueue("packing").build(),
        )
        return Receipt(item.name, reference, packer.pack(item.name))
    }

    override fun approve() {
        approved = true
    }
}

@WorkflowInterface
interface Packer {
    @WorkflowMethod
    fun pack(item: String): String
}

class PackerImpl : Packer {
    private val boxes = Workflow.newActivityStub(Boxes::class.java, ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofMinutes(5)).build())

    override fun pack(item: String): String = boxes.box(item)
}

/** Charges, gives up after a minute and waits for the charge to confirm that it was cancelled. */
@WorkflowInterface
interface Impatient {
    @WorkflowMethod
    fun run(): String
}

class ImpatientImpl : Impatient {
    private val payments = Workflow.newActivityStub(
        Payments::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofHours(1))
            .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
            .build(),
    )

    override fun run(): String {
        var charge: Promise<String>? = null
        val scope = Workflow.newCancellationScope(Runnable { charge = Async.function { payments.charge(100L) } })
        scope.run()
        Workflow.sleep(Duration.ofMinutes(1))
        scope.cancel()
        return try {
            charge!!.get()
        } catch (e: ActivityFailure) {
            "gave up: ${e.cause?.javaClass?.simpleName}"
        }
    }
}

/** Made only with a greeting, which a factory supplies. */
@WorkflowInterface
interface Greeter {
    @WorkflowMethod
    fun greet(name: String): String
}

class GreeterImpl(private val greeting: String) : Greeter {
    override fun greet(name: String) = "$greeting, $name"
}

object Greeters {
    @JvmStatic
    fun english(): Greeter = GreeterImpl("Hello")
}

/** Cannot be made at all: its constructor fails. */
@WorkflowInterface
interface Unmakeable {
    @WorkflowMethod
    fun run(): String
}

class UnmakeableImpl : Unmakeable {
    init {
        throw IllegalStateException("no configuration found")
    }

    override fun run() = "never"
}

/** A Kotlin data class without default values has no constructor that Jackson can use without the Kotlin module. */
data class Parcel(val label: String, val grams: Int)

@WorkflowInterface
interface Scales {
    @WorkflowMethod
    fun weigh(parcel: Parcel): Int
}

class ScalesImpl : Scales {
    override fun weigh(parcel: Parcel): Int = parcel.grams
}

/** The data converter of the workers of [Scales]: it knows how to make a [Parcel]. */
object Converters {
    @JvmField
    val parcels: DataConverter = DefaultDataConverter.newDefaultInstance().withPayloadConverterOverrides(
        JacksonJsonPayloadConverter(
            ObjectMapper().registerModule(
                SimpleModule().addDeserializer(
                    Parcel::class.java,
                    object : StdDeserializer<Parcel>(Parcel::class.java) {
                        override fun deserialize(parser: JsonParser, context: DeserializationContext): Parcel {
                            val node = parser.codec.readTree<JsonNode>(parser)
                            return Parcel(node.path("label").asText(), node.path("grams").asInt())
                        }
                    },
                ),
            ),
        ),
    )
}

@WorkflowInterface
interface Raffle {
    @WorkflowMethod
    fun draw(round: Int): String

    @SignalMethod
    fun next()
}

/** Draws a ticket at random, waits for [next], then continues as new once and draws another. */
class RaffleImpl : Raffle {
    private var next = false

    override fun draw(round: Int): String {
        val ticket = Workflow.sideEffect(String::class.java) { java.util.UUID.randomUUID().toString() }
        Workflow.await { next }
        if (round == 1) Workflow.continueAsNew(2)
        return ticket
    }

    override fun next() {
        next = true
    }
}

@WorkflowInterface
interface Lottery {
    @WorkflowMethod
    fun play(earlier: String): String
}

/** Draws with the SDK's own randomness, then continues as new once and draws again. */
class LotteryImpl : Lottery {
    override fun play(earlier: String): String {
        val drawn = "${Workflow.randomUUID()} ${Workflow.newRandom().nextInt()}"
        if (earlier.isEmpty()) Workflow.continueAsNew(drawn)
        return "$earlier | $drawn"
    }
}
