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

import com.ionspin.kotlin.bignum.decimal.BigDecimal
import dev.ohs.fhir.engine.index.SearchParamDefinition
import dev.ohs.fhir.engine.index.SearchParamType
import dev.ohs.fhir.engine.search.DateClientParam
import dev.ohs.fhir.engine.search.NumberClientParam
import dev.ohs.fhir.engine.search.Operation
import dev.ohs.fhir.engine.search.Order
import dev.ohs.fhir.engine.search.QuantityClientParam
import dev.ohs.fhir.engine.search.ReferenceClientParam
import dev.ohs.fhir.engine.search.Search
import dev.ohs.fhir.engine.search.StringClientParam
import dev.ohs.fhir.engine.search.StringFilterModifier
import dev.ohs.fhir.engine.search.TokenClientParam
import dev.ohs.fhir.engine.search.UriClientParam
import dev.ohs.fhir.engine.search.filter.DateParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.NumberParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.QuantityParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.ReferenceParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.StringParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.TokenFilterValue
import dev.ohs.fhir.engine.search.filter.TokenParamFilterCriterion
import dev.ohs.fhir.engine.search.filter.UriParamFilterCriterion
import dev.ohs.fhir.model.r4.FhirDate
import dev.ohs.fhir.model.r4.FhirDateTime
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.SearchParameter.SearchComparator
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.util.flattenEntries

internal data class ParsedSearch(
  val pageSearch: Search,
  val countSearch: Search,
  val summaryCountOnly: Boolean,
  val count: Int,
  val offset: Int,
)

/** Translates HTTP query parameters into a `kotlin-fhir-engine` [Search]. */
internal object SearchQueryParser {

  private const val PARAM_COUNT = "_count"
  private const val PARAM_OFFSET = "_offset"
  private const val PARAM_SORT = "_sort"
  private const val PARAM_SUMMARY = "_summary"
  private const val PARAM_FORMAT = "_format"
  private const val PARAM_LAST_UPDATED = "_lastUpdated"

  private val DATE_ONLY_REGEX = Regex("^\\d{4}(-\\d{2}(-\\d{2})?)?$")
  private val COMPARATORS_BY_CODE: Map<String, SearchComparator> =
    SearchComparator.entries.associateBy { it.code }

  fun parse(
    resourceType: ResourceType,
    parameters: Parameters,
    config: FhirServerConfig,
  ): ParsedSearch {
    val definitionsByName = config.searchParamLookup(resourceType).associateBy { it.name }

    var count = config.defaultPageSize
    var offset = 0
    var summaryCountOnly = false
    val sortParams = mutableListOf<String>()
    val filterEntries = mutableListOf<Pair<String, String>>()

    for ((rawKey, rawValue) in parameters.flattenEntries()) {
      when (rawKey) {
        PARAM_COUNT -> {
          val parsed =
            rawValue.toIntOrNull() ?: throw badQuery("Invalid '_count' parameter: '$rawValue'.")
          if (parsed < 0) throw badQuery("'_count' must be non-negative.")
          count = parsed.coerceAtMost(config.maxPageSize)
        }
        PARAM_OFFSET -> {
          val parsed =
            rawValue.toIntOrNull() ?: throw badQuery("Invalid '_offset' parameter: '$rawValue'.")
          if (parsed < 0) throw badQuery("'_offset' must be non-negative.")
          offset = parsed
        }
        PARAM_SORT -> {
          rawValue.split(",").filter { it.isNotBlank() }.forEach { sortParams.add(it) }
        }
        PARAM_SUMMARY -> {
          when (rawValue) {
            "count" -> summaryCountOnly = true
            "false" -> summaryCountOnly = false
            else ->
              throw badQuery(
                "Unsupported '_summary' value '$rawValue'. Only '_summary=count' is supported.",
              )
          }
        }
        PARAM_FORMAT -> {
          // Accepted as a no-op when JSON is requested.
        }
        else -> filterEntries.add(rawKey to rawValue)
      }
    }

    val pageSearch = Search(type = resourceType, count = count, from = offset)
    // Build a separate filter-only Search for total counts so sort/GROUP BY and LIMIT/OFFSET do
    // not distort engine.count(...).
    val countSearch = Search(type = resourceType)

    for ((rawKey, rawValue) in filterEntries) {
      if (rawValue.isBlank()) continue
      val keyParts = rawKey.split(":", limit = 2)
      val paramName = keyParts[0]
      val modifier = keyParts.getOrNull(1)

      val definition =
        definitionsByName[paramName]
          ?: throw badQuery(
            "Unknown or unsupported search parameter '$paramName' for ${resourceType.name}.",
          )

      val orValues = rawValue.split(",").filter { it.isNotEmpty() }
      if (orValues.isEmpty()) continue
      applyFilter(pageSearch, definition, modifier, orValues)
      applyFilter(countSearch, definition, modifier, orValues)
    }

    // Engine supports a single sort parameter; apply the first requested sort field.
    sortParams.firstOrNull()?.let { sortSpec ->
      val descending = sortSpec.startsWith("-")
      val sortName = sortSpec.removePrefix("-")
      val definition =
        definitionsByName[sortName]
          ?: throw badQuery(
            "Unknown or unsupported '_sort' parameter '$sortName' for ${resourceType.name}.",
          )
      val order = if (descending) Order.DESCENDING else Order.ASCENDING
      when (definition.type) {
        SearchParamType.STRING -> pageSearch.sort(StringClientParam(definition.name), order)
        SearchParamType.NUMBER -> pageSearch.sort(NumberClientParam(definition.name), order)
        SearchParamType.DATE -> pageSearch.sort(DateClientParam(definition.name), order)
        else ->
          throw badQuery(
            "Sorting by parameter '$sortName' of type ${definition.type} is not supported.",
          )
      }
    }

    return ParsedSearch(
      pageSearch = pageSearch,
      countSearch = countSearch,
      summaryCountOnly = summaryCountOnly,
      count = count,
      offset = offset,
    )
  }

  private fun applyFilter(
    search: Search,
    definition: SearchParamDefinition,
    modifier: String?,
    orValues: List<String>,
  ) {
    when (definition.type) {
      SearchParamType.STRING -> {
        val stringModifier =
          when (modifier) {
            null -> StringFilterModifier.STARTS_WITH
            "exact" -> StringFilterModifier.MATCHES_EXACTLY
            "contains" -> StringFilterModifier.CONTAINS
            else ->
              throw badQuery(
                "Unsupported modifier ':$modifier' for string parameter '${definition.name}'.",
              )
          }
        val criteria =
          Array<StringParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            {
              this.modifier = stringModifier
              this.value = orValues[i]
            }
          }
        search.filter(StringClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.TOKEN -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for token parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<TokenParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            val (system, code) = parseToken(orValues[i])
            ({
              this.value =
                if (system == null) {
                  TokenFilterValue.string(code)
                } else {
                  TokenFilterValue.coding(system, code)
                }
            })
          }
        search.filter(TokenClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.DATE -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for date parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<DateParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            val (comparator, dateStr) = extractComparator(orValues[i])
            val isDateOnly =
              definition.name != PARAM_LAST_UPDATED && DATE_ONLY_REGEX.matches(dateStr)
            if (isDateOnly) {
              val parsedDate =
                try {
                  FhirDate.fromString(dateStr)
                } catch (e: Exception) {
                  throw badQuery("Invalid date value '$dateStr' for '${definition.name}'.", e)
                }
              ({
                this.prefix = comparator ?: SearchComparator.Eq
                this.value = of(parsedDate)
              })
            } else {
              val parsedDateTime =
                try {
                  FhirDateTime.fromString(dateStr)
                } catch (e: Exception) {
                  throw badQuery("Invalid dateTime value '$dateStr' for '${definition.name}'.", e)
                }
              ({
                this.prefix = comparator ?: SearchComparator.Eq
                this.value = of(parsedDateTime)
              })
            }
          }
        search.filter(DateClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.NUMBER -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for number parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<NumberParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            val (comparator, numStr) = extractComparator(orValues[i])
            val decimal =
              try {
                BigDecimal.parseString(numStr)
              } catch (e: Exception) {
                throw badQuery("Invalid number value '$numStr' for '${definition.name}'.", e)
              }
            ({
              this.prefix = comparator ?: SearchComparator.Eq
              this.value = decimal
            })
          }
        search.filter(NumberClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.QUANTITY -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for quantity parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<QuantityParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            val (comparator, qtyStr) = extractComparator(orValues[i])
            val parts = qtyStr.split("|")
            val decimal =
              try {
                BigDecimal.parseString(parts[0])
              } catch (e: Exception) {
                throw badQuery("Invalid quantity value '$qtyStr' for '${definition.name}'.", e)
              }
            val system = if (parts.size >= 3) parts[1].ifEmpty { null } else null
            val unit = if (parts.size >= 2) parts.last().ifEmpty { null } else null
            ({
              this.prefix = comparator ?: SearchComparator.Eq
              this.value = decimal
              this.system = system
              this.unit = unit
            })
          }
        search.filter(QuantityClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.REFERENCE -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for reference parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<ReferenceParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            { this.value = orValues[i] }
          }
        search.filter(ReferenceClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      SearchParamType.URI -> {
        if (modifier != null) {
          throw badQuery(
            "Unsupported modifier ':$modifier' for uri parameter '${definition.name}'.",
          )
        }
        val criteria =
          Array<UriParamFilterCriterion.() -> Unit>(orValues.size) { i ->
            { this.value = orValues[i] }
          }
        search.filter(UriClientParam(definition.name), *criteria, operation = Operation.OR)
      }
      else ->
        throw badQuery(
          "Search parameter '${definition.name}' of type ${definition.type} is not supported.",
        )
    }
  }

  private fun parseToken(raw: String): Pair<String?, String> {
    val sepIdx = raw.indexOf('|')
    if (sepIdx < 0) return null to raw
    val system = raw.substring(0, sepIdx)
    val code = raw.substring(sepIdx + 1)
    if (system.isEmpty()) {
      throw badQuery("Token search with empty system ('|$code') is not supported.")
    }
    if (code.isEmpty()) {
      throw badQuery("Token search without code ('$system|') is not supported.")
    }
    return system to code
  }

  private fun extractComparator(raw: String): Pair<SearchComparator?, String> {
    if (raw.length > 2) {
      val candidate = COMPARATORS_BY_CODE[raw.substring(0, 2)]
      if (candidate != null) {
        return candidate to raw.substring(2)
      }
    }
    return null to raw
  }

  private fun badQuery(message: String, cause: Throwable? = null): FhirHttpException =
    FhirHttpException(
      status = HttpStatusCode.BadRequest,
      issueType = OperationOutcome.IssueType.Invalid,
      message = message,
      cause = cause,
    )
}
