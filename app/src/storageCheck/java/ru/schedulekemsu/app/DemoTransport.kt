package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider

internal enum class DemoMode { ONLINE, OFFLINE, SLOW, ERROR, PARTIAL }

/** The request cookies select the identity even after restart or concurrent account replacement. */
internal class DemoTransport(
  private val waitForResponse: suspend (Long) -> Unit = { delay(it) },
  private val avatar: (Int) -> ByteArray,
) {
  val status = StaticNetworkStatusProvider()

  @Volatile
  private var mode = DemoMode.ONLINE

  fun select(next: DemoMode) {
    mode = next
    status.update(ScheduleConnection(online = next != DemoMode.OFFLINE))
  }

  fun api(network: NetworkCoordinator): EiosApi {
    val client = client()
    return EiosApi(
      androidVersion = "demo",
      version = "1",
      baseUrl = "https://demo.invalid/",
      client = client,
      coordinator = network,
      browser = true,
      isOffline = { !status.current().online },
    )
  }

  internal fun client() = HttpClient(MockEngine) {
    configureEiosHttp()
    engine { addHandler { request -> handle(request) } }
  }

  private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
    val path = request.url.encodedPath
    when (mode) {
      DemoMode.OFFLINE -> throw IOException("Demo offline")

      DemoMode.SLOW -> waitForResponse(2_000)

      DemoMode.ERROR -> return json("{}", HttpStatusCode.ServiceUnavailable)

      DemoMode.PARTIAL -> if (path == "${ROOT}groupList" &&
        request.url.parameters["facultyId"] == "2"
      ) {
        throw SocketTimeoutException("Demo faculty unavailable")
      }

      DemoMode.ONLINE -> Unit
    }
    if (path == EiosApi.WEB_AUTH + "auth") {
      val form = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
      val account = accounts.find { form["login"]?.jsonPrimitive?.content == "demo$it" }
      if (account == null || form["password"]?.jsonPrimitive?.content != "demo") {
        return json("""{"message":"invalid password"}""", HttpStatusCode.Unauthorized)
      }
      return session(account)
    }
    val cookies = request.headers[HttpHeaders.Cookie].orEmpty().split(';').map(String::trim)
    val account =
      accounts.find { "accessToken=demo-a$it" in cookies || "refreshToken=demo-r$it" in cookies }
        ?: return json("{}", HttpStatusCode.Unauthorized)
    return authorized(request, account)
  }

  private fun MockRequestHandleScope.authorized(
    request: HttpRequestData,
    account: Int,
  ): HttpResponseData {
    val photo = "private/user-photos/demo$account.png"
    val parameters = request.url.parameters
    return when (request.url.encodedPath) {
      EiosApi.WEB_AUTH + "refresh-token" -> session(account)

      EiosApi.WEB_AUTH + "clear-tokens" -> json("""{"success":true}""")

      EiosApi.WEB_PROFILE -> json("""{"userInfo":${demoIdentity(account)}}""")

      "/api/security/users/photo" -> json("""{"success":true,"photoPath":"$photo"}""")

      "/api/storage/$photo" -> respond(
        avatar(account),
        headers = headers { append(HttpHeaders.ContentType, "image/png") },
      )

      EiosApi.OWN_SCHEDULE -> json(demoMatrix(account))

      "${ROOT}currentDayInfo" -> json(demoCalendar(kemerovoDay()))

      "${ROOT}teacherList2" -> json("""{"teacherList":[{"prepId":7,"fio":"$DEMO_TEACHER"}]}""")

      "${ROOT}facultyList" -> json(DEMO_FACULTIES)

      "${ROOT}groupList" -> byId(parameters["facultyId"]) { id ->
        """{"result":[{"Id":$id,"GroupName":"${demoGroup(id)}"}]}"""
      }

      "${ROOT}groupSchedule" -> byId(parameters["groupId"], ::demoMatrix)

      "${ROOT}prepScheduleById" -> if (parameters["prepId"] ==
        "7"
      ) {
        json(demoMatrix(1))
      } else {
        missing()
      }

      else -> missing()
    }
  }

  private fun MockRequestHandleScope.byId(id: String?, body: (Int) -> String): HttpResponseData =
    accounts.find { it.toString() == id }?.let { json(body(it)) } ?: missing()

  private fun MockRequestHandleScope.missing() = json("{}", HttpStatusCode.NotFound)

  private fun MockRequestHandleScope.session(account: Int): HttpResponseData {
    val body = """{"success":true,"accessToken":"demo-a$account","refreshToken":"demo-r$account",
      "userInfo":${demoIdentity(account)}}"""
    return respond(
      body,
      headers = headers {
        append(HttpHeaders.ContentType, "application/json")
        append(HttpHeaders.SetCookie, "accessToken=demo-a$account; Path=/; Secure; HttpOnly")
        append(HttpHeaders.SetCookie, "refreshToken=demo-r$account; Path=/; Secure; HttpOnly")
      },
    )
  }

  private fun MockRequestHandleScope.json(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
  ) = respond(body, status, headers { append(HttpHeaders.ContentType, "application/json") })

  private companion object {
    const val ROOT = "/api/schedule/integration/"
    val accounts = 1..2
  }
}
