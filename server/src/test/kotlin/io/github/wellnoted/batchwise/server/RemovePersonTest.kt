package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.auth.TokenRecord
import io.github.wellnoted.batchwise.server.auth.Tokens
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemovePersonTest {
    @Test
    fun aRemovedPersonComesOffWhatsAheadInOneChangeThatUndoes() {
        val dir = Files.createTempDirectory("bw-remove-person")
        val store = FileStore(dir)
        val service = BatchWiseService(store)
        val today = service.today()
        val next = IsoDates.plusDays(today, 1)
        fun meal(id: String, date: String, vararg who: String) = Change.UpsertPlanEntry(PlanEntry(id, date, "dinner", MealSource.External("Pizza"), who.map { Attendee(it) }))
        runBlocking {
            service.submit(Principal.admin("setup", "setup"), "seed", listOf(
                Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2200.0)), Change.UpsertPerson(Person("alex", "Alex", kcalOverride = 1800.0)),
                meal("past", IsoDates.plusDays(today, -1), "sam", "alex"), meal("eaten", today, "sam", "alex"),
                meal("shared", next, "sam", "alex"), meal("alone", next, "alex"), Change.SetEaten("eaten", "alex", today),
            ))
            store.updateTokens { it +
                TokenRecord("dev", "Laptop", Tokens.hash("bw_people_device"), Tokens.parseScopes(listOf("all=direct")), admin = true, createdAt = "t") +
                TokenRecord("agent", "Agent", Tokens.hash("bw_people_agent"), Tokens.parseScopes(listOf("all=direct")), createdAt = "t") }
        }
        fun meals() = service.snapshot.data.plan.associate { e -> e.id to e.attendees.map { it.personId } }
        val before = meals()
        testApplication {
            application { batchWiseModule(service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to dir.toString())), PageFetcher()) }
            suspend fun remove(id: String, token: String = "bw_people_device") = client.delete("/api/household/people/$id") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, remove("alex", "bw_people_agent").status)
            assertEquals(HttpStatusCode.NotFound, remove("nobody").status)
            val r = remove("alex")
            assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
            assertEquals(listOf("sam"), service.snapshot.data.household.people.map { it.id })
            assertEquals(mapOf("past" to listOf("sam", "alex"), "eaten" to listOf("sam", "alex"), "shared" to listOf("sam")), meals())

            val last = remove("sam")
            assertEquals(HttpStatusCode.BadRequest, last.status)
            assertTrue("only person in the household" in last.bodyAsText())

            val id = Json.parseToJsonElement(r.bodyAsText()).jsonObject["auditId"]!!.jsonPrimitive.content
            assertEquals(HttpStatusCode.OK, client.post("/api/audit/$id/undo") { bearerAuth("bw_people_device"); setBody("{}") }.status)
            assertEquals(listOf("sam", "alex"), service.snapshot.data.household.people.map { it.id })
            assertEquals(before, meals())
        }
    }

    @Test
    fun aMealFromBeforeATripDoesntStopSomeoneBeingRemoved() {
        val service = BatchWiseService(FileStore(Files.createTempDirectory("bw-remove-traveler")))
        val admin = Principal.admin("setup", "setup")
        val next = IsoDates.plusDays(service.today(), 1)
        fun person(id: String, trip: String? = null) = Change.UpsertPerson(Person(id, id, kcalOverride = 2000.0, tripId = trip))
        runBlocking {
            service.submit(admin, "seed", listOf(person("sam"), person("alex"), person("robin"),
                Change.UpsertPlanEntry(PlanEntry("m", next, "dinner", MealSource.External("Pizza"), listOf("sam", "alex", "robin").map { Attendee(it) }))))
            service.submit(admin, "Robin travels", listOf(person("robin", "trip-1")))
            service.removePerson(admin, "alex")
        }
        assertEquals(listOf("sam", "robin"), service.snapshot.data.plan.single().attendees.map { it.personId })
    }
}
