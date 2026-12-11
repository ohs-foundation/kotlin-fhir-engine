/*
 * Copyright 2026 Open Health Stack Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.ohs.fhir.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class JsonPatchTest {

  @Test
  fun `applies add replace and remove on nested objects and arrays`() {
    val target =
      FhirJson.parseToJsonElement(
          """
          {
            "resourceType": "Patient",
            "id": "p1",
            "active": true,
            "name": [{"family": "Smith", "given": ["Jane"]}]
          }
          """
            .trimIndent(),
        )
        .jsonObject

    val patch =
      """
      [
        {"op": "replace", "path": "/name/0/family", "value": "Doe"},
        {"op": "add", "path": "/name/0/given/-", "value": "Marie"},
        {"op": "add", "path": "/gender", "value": "female"},
        {"op": "remove", "path": "/active"}
      ]
      """
        .trimIndent()

    val result = JsonPatch.apply(target, patch)

    result["active"] shouldBe null
    result["gender"]?.jsonPrimitive?.content shouldBe "female"
    val name = result["name"]!!.jsonArray[0].jsonObject
    name["family"]?.jsonPrimitive?.content shouldBe "Doe"
    name["given"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("Jane", "Marie")
  }

  @Test
  fun `unescapes RFC 6901 tilde sequences in pointer segments`() {
    val target = JsonObject(mapOf("a/b" to JsonPrimitive("old"), "m~n" to JsonPrimitive("old2")))
    val patch =
      """
      [
        {"op": "replace", "path": "/a~1b", "value": "new"},
        {"op": "replace", "path": "/m~0n", "value": "new2"}
      ]
      """
        .trimIndent()

    val result = JsonPatch.apply(target, patch)

    result["a/b"]?.jsonPrimitive?.content shouldBe "new"
    result["m~n"]?.jsonPrimitive?.content shouldBe "new2"
  }

  @Test
  fun `rejects modifying immutable resourceType or id`() {
    val target =
      JsonObject(mapOf("resourceType" to JsonPrimitive("Patient"), "id" to JsonPrimitive("p1")))

    val err1 =
      shouldThrow<FhirHttpException> {
        JsonPatch.apply(
          target,
          """[{"op": "replace", "path": "/resourceType", "value": "Observation"}]""",
        )
      }
    err1.status shouldBe HttpStatusCode.UnprocessableEntity

    val err2 =
      shouldThrow<FhirHttpException> {
        JsonPatch.apply(target, """[{"op": "replace", "path": "/id", "value": "p2"}]""")
      }
    err2.status shouldBe HttpStatusCode.UnprocessableEntity
  }

  @Test
  fun `rejects unsupported operations and enforces maxOperations`() {
    val target = JsonObject(mapOf("a" to JsonArray(emptyList())))

    val unsupported =
      shouldThrow<FhirHttpException> {
        JsonPatch.apply(target, """[{"op": "move", "from": "/a", "path": "/b"}]""")
      }
    unsupported.status shouldBe HttpStatusCode.UnprocessableEntity

    val tooMany =
      shouldThrow<FhirHttpException> {
        JsonPatch.apply(
          target,
          """[{"op": "add", "path": "/a/-", "value": 1}, {"op": "add", "path": "/a/-", "value": 2}]""",
          maxOperations = 1,
        )
      }
    tooMany.status shouldBe HttpStatusCode.BadRequest
  }
}
