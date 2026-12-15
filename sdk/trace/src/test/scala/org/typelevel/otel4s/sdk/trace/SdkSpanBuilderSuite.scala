/*
 * Copyright 2023 Typelevel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.typelevel.otel4s.sdk.trace

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.IOLocal
import cats.effect.Resource
import cats.effect.std.Random
import cats.syntax.all._
import munit.CatsEffectSuite
import munit.ScalaCheckEffectSuite
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalacheck.Test
import org.scalacheck.effect.PropF
import org.typelevel.otel4s.Attributes
import org.typelevel.otel4s.sdk.TelemetryResource
import org.typelevel.otel4s.sdk.common.InstrumentationScope
import org.typelevel.otel4s.sdk.context.Context
import org.typelevel.otel4s.sdk.data.LimitedData
import org.typelevel.otel4s.sdk.trace.SdkSpanBuilderSuite.LinkDataInput
import org.typelevel.otel4s.sdk.trace.data.LinkData
import org.typelevel.otel4s.sdk.trace.exporter.InMemorySpanExporter
import org.typelevel.otel4s.sdk.trace.exporter.SpanExporter
import org.typelevel.otel4s.sdk.trace.processor.SimpleSpanProcessor
import org.typelevel.otel4s.sdk.trace.processor.SpanProcessor
import org.typelevel.otel4s.sdk.trace.samplers.Sampler
import org.typelevel.otel4s.sdk.trace.scalacheck.Arbitraries._
import org.typelevel.otel4s.sdk.trace.scalacheck.Gens
import org.typelevel.otel4s.trace.SpanBuilder
import org.typelevel.otel4s.trace.SpanContext
import org.typelevel.otel4s.trace.SpanFinalizer
import org.typelevel.otel4s.trace.SpanKind
import org.typelevel.otel4s.trace.TraceScope
import org.typelevel.otel4s.trace.meta.InstrumentMeta
import scodec.bits.ByteVector

import scala.concurrent.duration._

class SdkSpanBuilderSuite extends CatsEffectSuite with ScalaCheckEffectSuite {

  test("defaults") {
    PropF.forAllF { (name: String, scope: InstrumentationScope) =>
      for {
        traceScope <- createTraceScope
        inMemory <- InMemorySpanExporter.create[IO](None)
        tracerState <- createState(inMemory)
      } yield {
        val builder = SdkSpanBuilder(name, scope, tracerState, traceScope)
        val state = builder.mkState

        assertEquals(builder.name, name)
        assertEquals(state.parent, SpanBuilder.Parent.Propagate)
        assertEquals(state.spanKind, None)
        assertEquals(state.links, Vector.empty)
        assertEquals(state.attributes, Attributes.empty)
        assertEquals(state.startTimestamp, None)
      }
    }
  }

  test("create a span with the configured parameters") {
    PropF.forAllF {
      (
          name: String,
          scope: InstrumentationScope,
          parent: Option[SpanContext],
          kind: SpanKind,
          startTimestamp: Option[FiniteDuration],
          linkDataInput: LinkDataInput,
          attributes: Attributes
      ) =>
        for {
          traceScope <- createTraceScope
          inMemory <- InMemorySpanExporter.create[IO](None)
          spanLimits = SpanLimits.builder
            .withMaxNumberOfAttributesPerLink(
              linkDataInput.maxNumberOfAttributes
            )
            .build
          state <- createState(inMemory, spanLimits)
          _ <- {
            val builder: SpanBuilder[IO] =
              SdkSpanBuilder(name, scope, state, traceScope)

            val withParent =
              parent.foldLeft(builder)(_.withParent(_))

            val withTimestamp =
              startTimestamp.foldLeft(withParent)(_.withStartTimestamp(_))

            val withLinks = linkDataInput.items.foldLeft(withTimestamp) { (b, link) =>
              b.addLink(link.spanContext, link.attributes.toSeq)
            }

            val withAttributes =
              withLinks.addAttributes(attributes.toSeq)

            val withKind =
              withAttributes.withSpanKind(kind)

            withKind.build.use(IO.pure)
          }
          spans <- inMemory.finishedSpans
        } yield {
          val links = linkDataInput.toLinks
          val expectedRandomFlag =
            parent
              .filter(_.isValid)
              .exists(_.traceFlags.isTraceIdRandom) || parent.forall(!_.isValid)

          assertEquals(spans.map(_.spanContext.isValid), List(true))
          assertEquals(spans.map(_.spanContext.isRemote), List(false))
          assertEquals(spans.map(_.spanContext.isSampled), List(true))
          assertEquals(
            spans.map(_.spanContext.traceFlags.isTraceIdRandom),
            List(expectedRandomFlag)
          )
          assertEquals(spans.map(_.name), List(name))
          assertEquals(spans.map(_.parentSpanContext), List(parent))
          assertEquals(spans.map(_.kind), List(kind))
          assertEquals(spans.map(_.links.elements), List(links))
          assertEquals(spans.map(_.attributes.elements), List(attributes))
          assertEquals(spans.map(_.instrumentationScope), List(scope))
          assertEquals(spans.map(_.resource), List(state.resource))
        }
    }
  }

  test("create a propagating span when the sampling decision is Drop") {
    PropF.forAllF { (name: String, scope: InstrumentationScope) =>
      for {
        traceScope <- createTraceScope
        inMemory <- InMemorySpanExporter.create[IO](None)
        state <- createState(inMemory, sampler = Sampler.alwaysOff)
        builder = SdkSpanBuilder(name, scope, state, traceScope)
        span <- builder.build.use(IO.pure)
        spans <- inMemory.finishedSpans
      } yield {
        assertEquals(span.context.isValid, true)
        assertEquals(span.context.isRemote, false)
        assertEquals(span.context.isSampled, false)
        assertEquals(span.context.traceFlags.isTraceIdRandom, true)
        assertEquals(spans, Nil)
      }
    }
  }

  test("create a root span with random-trace-id bit when id generator is random") {
    for {
      traceScope <- createTraceScope
      inMemory <- InMemorySpanExporter.create[IO](None)
      state <- createState(
        inMemory,
        SpanLimits.default,
        Sampler.alwaysOn,
        SdkSpanBuilderSuite.TestIdGenerator(randomTraceId = true)
      )
      builder = SdkSpanBuilder("span", InstrumentationScope.builder("scope").build, state, traceScope)
      span <- builder.build.use(IO.pure)
    } yield {
      assertEquals(span.context.traceFlags.isTraceIdRandom, true)
      assertEquals(span.context.traceFlags.isSampled, true)
    }
  }

  test("create a root span without random-trace-id bit when id generator is not random") {
    for {
      traceScope <- createTraceScope
      inMemory <- InMemorySpanExporter.create[IO](None)
      state <- createState(
        inMemory,
        SpanLimits.default,
        Sampler.alwaysOn,
        SdkSpanBuilderSuite.TestIdGenerator(randomTraceId = false)
      )
      builder = SdkSpanBuilder("span", InstrumentationScope.builder("scope").build, state, traceScope)
      span <- builder.build.use(IO.pure)
    } yield {
      assertEquals(span.context.traceFlags.isTraceIdRandom, false)
      assertEquals(span.context.traceFlags.isSampled, true)
    }
  }

  test("propagate random-trace-id bit from parent span") {
    for {
      traceScope <- createTraceScope
      inMemory <- InMemorySpanExporter.create[IO](None)
      state <- createState(
        inMemory,
        SpanLimits.default,
        Sampler.alwaysOn,
        SdkSpanBuilderSuite.TestIdGenerator(randomTraceId = true)
      )
      parentBuilder = SdkSpanBuilder("parent", InstrumentationScope.builder("scope").build, state, traceScope)
      childBuilder = SdkSpanBuilder("child", InstrumentationScope.builder("scope").build, state, traceScope)
      childFlags <- parentBuilder.build.use { _ =>
        childBuilder.build.use(span => IO.pure(span.context.traceFlags))
      }
    } yield {
      assertEquals(childFlags.isTraceIdRandom, true)
      assertEquals(childFlags.isSampled, true)
    }
  }

  test("unmanaged handle traces the actual span, restores scope, and keeps it open until completion") {
    for {
      traceScope <- createTraceScope
      exporter <- InMemorySpanExporter.create[IO](None)
      state <- createState(exporter)
      builder = SdkSpanBuilder("handle", InstrumentationScope.builder("scope").build, state, traceScope)
      handle <- builder.build.startUnmanagedHandle
      before <- traceScope.current
      current <- handle.trace(traceScope.current)
      _ <- handle.trace(builder.build.use_)
      failure = new RuntimeException("traced work failed")
      result <- handle.trace(IO.raiseError[Unit](failure)).attempt
      after <- traceScope.current
      unfinished <- exporter.finishedSpans
      _ <- handle.complete(Resource.ExitCase.Succeeded)
      spans <- exporter.finishedSpans
    } yield {
      assertEquals(before, None)
      assertEquals(current, Some(handle.span.context))
      assertEquals(result, Left(failure))
      assertEquals(after, None)
      assertEquals(unfinished.map(_.name), List("handle"))
      assertEquals(unfinished.map(_.parentSpanContext), List(Some(handle.span.context)))
      assertEquals(spans.map(_.spanContext), List(handle.span.context))
    }
  }

  List(Resource.ExitCase.Succeeded, Resource.ExitCase.Canceled, Resource.ExitCase.Errored(new RuntimeException("boom")))
    .foreach { outcome =>
      test(s"unmanaged handle applies composed finalizers once for $outcome and honors the first timestamp") {
        val strategy = SpanFinalizer.Strategy.combine(
          { case `outcome` => SpanFinalizer.updateName("first") },
          { case `outcome` => SpanFinalizer.updateName("finished") }
        )
        for {
          traceScope <- createTraceScope
          exporter <- InMemorySpanExporter.create[IO](None)
          state <- createState(exporter)
          builder = SdkSpanBuilder("handle", InstrumentationScope.builder("scope").build, state, traceScope)
          handle <- builder.withStartTimestamp(1.second).withFinalizationStrategy(strategy).build.startUnmanagedHandle
          _ <- handle.complete(outcome, 2.seconds)
          _ <- handle.complete(Resource.ExitCase.Succeeded, 3.seconds)
          spans <- exporter.finishedSpans
        } yield {
          assertEquals(spans.map(_.name), List("finished"))
          assertEquals(spans.map(_.endTimestamp), List(Some(2.seconds)))
        }
      }
    }

  test("later completions return while the first completion is still running in the span scope") {
    for {
      traceScope <- createTraceScope
      exporter <- InMemorySpanExporter.create[IO](None)
      state <- createState(exporter)
      entered <- Deferred[IO, Option[SpanContext]]
      release <- Deferred[IO, Unit]
      processor = new SpanProcessor.Unsealed[IO] {
        val name = "blocking"
        val onStart = SpanProcessor.OnStart.noop[IO]
        val onEnd = SpanProcessor.OnEnd[IO] { span =>
          traceScope.current.flatMap(entered.complete).void *> release.get *> state.spanProcessor.onEnd(span)
        }
        val forceFlush = IO.unit
      }
      builder = SdkSpanBuilder(
        "handle",
        InstrumentationScope.builder("scope").build,
        state.copy(spanProcessor = processor),
        traceScope
      )
      handle <- builder.build.startUnmanagedHandle
      first <- handle.complete(Resource.ExitCase.Succeeded).start
      current <- entered.get
      _ <- handle.complete(Resource.ExitCase.Canceled).timeout(2.seconds)
      _ <- release.complete(())
      _ <- first.joinWithNever
      spans <- exporter.finishedSpans
    } yield {
      assertEquals(current, Some(handle.span.context))
      assertEquals(spans.size, 1)
    }
  }

  test("unmanaged handles respect noop scopes and dropped sampling") {
    for {
      traceScope <- createTraceScope
      exporter <- InMemorySpanExporter.create[IO](None)
      state <- createState(exporter, sampler = Sampler.alwaysOff)
      builder = SdkSpanBuilder("handle", InstrumentationScope.builder("scope").build, state, traceScope)
      dropped <- builder.build.startUnmanagedHandle
      current <- dropped.trace(traceScope.current)
      noop <- traceScope.noopScope(builder.build.startUnmanagedHandle)
      _ <- dropped.complete(Resource.ExitCase.Succeeded)
      _ <- noop.complete(Resource.ExitCase.Succeeded)
      spans <- exporter.finishedSpans
    } yield {
      assertEquals(current, Some(dropped.span.context))
      assert(dropped.span.context.isValid)
      assert(!dropped.span.context.isSampled)
      assert(!noop.span.context.isValid)
      assertEquals(spans, Nil)
    }
  }

  private def createTraceScope: IO[TraceScope[IO, Context]] =
    IOLocal(Context.root).map(_.asLocal).map { implicit local =>
      SdkTraceScope.fromLocal[IO]
    }

  private def createState(
      exporter: SpanExporter[IO],
      spanLimits: SpanLimits = SpanLimits.default,
      sampler: Sampler[IO] = Sampler.alwaysOn
  ): IO[TracerSharedState[IO]] =
    Random.scalaUtilRandom[IO].flatMap { implicit random =>
      createState(exporter, spanLimits, sampler, IdGenerator.random[IO])
    }

  private def createState(
      exporter: SpanExporter[IO],
      spanLimits: SpanLimits,
      sampler: Sampler[IO],
      idGenerator: IdGenerator[IO]
  ): IO[TracerSharedState[IO]] =
    SpanStorage.create[IO].map { spanStorage =>
      TracerSharedState(
        idGenerator,
        TelemetryResource.default,
        spanLimits,
        sampler,
        SimpleSpanProcessor(exporter),
        spanStorage,
        InstrumentMeta.enabled
      )
    }

  override protected def scalaCheckTestParameters: Test.Parameters =
    super.scalaCheckTestParameters
      .withMinSuccessfulTests(10)
      .withMaxSize(10)

}

object SdkSpanBuilderSuite {
  private[trace] final case class TestIdGenerator(randomTraceId: Boolean) extends IdGenerator.Unsealed[IO] {
    private val traceId = ByteVector.fromValidHex("0102030405060708090a0b0c0d0e0f10")
    private val spanId = ByteVector.fromValidHex("0102030405060708")

    override def generateSpanId: IO[ByteVector] = IO.pure(spanId)
    override def generateTraceId: IO[ByteVector] = IO.pure(traceId)
    override private[trace] val canSkipIdValidation: Boolean = true
    override private[trace] val generatesRandomTraceId: Boolean = randomTraceId
  }

  final case class LinkDataInput(
      maxNumberOfAttributes: Int,
      items: Vector[LinkDataInput.LinkItem]
  ) {
    def toLinks: Vector[LinkData] =
      items.map { case LinkDataInput.LinkItem(spanContext, attributes) =>
        LinkData(
          spanContext,
          LimitedData
            .attributes(maxNumberOfAttributes, Int.MaxValue)
            .appendAll(attributes)
        )
      }
  }

  object LinkDataInput {
    final case class LinkItem(spanContext: SpanContext, attributes: Attributes)

    private def linkItemGen(maxNumberOfAttributes: Int): Gen[LinkItem] =
      for {
        spanContext <- Gens.spanContext
        attributes <- Gens.attributes(maxNumberOfAttributes)
        extraAttributes <- Gens.nonEmptyVector(Gens.attribute)
      } yield LinkItem(
        spanContext,
        attributes ++ extraAttributes.toVector.to(Attributes)
      )

    private[trace] implicit val LinkDataInputArbitrary: Arbitrary[LinkDataInput] =
      Arbitrary(
        for {
          maxNumberOfAttributes <- Gen.choose(0, 100)
          items <- Gen.listOf(linkItemGen(maxNumberOfAttributes))
        } yield LinkDataInput(maxNumberOfAttributes, items.toVector)
      )
  }
}
