package nebflow.neblink

import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.FunSuite
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.PathUtil

import java.nio.file.Files

class LocalAccountOwnershipSpec extends FunSuite:

  test("ownership refuses mismatched and unprovable identities") {
    assertEquals(DeviceCredential.accountRefusal(Right(None), Some("new")), None)
    assertEquals(DeviceCredential.accountRefusal(Right(Some("same")), Some("same")), None)
    assertEquals(DeviceCredential.accountRefusal(Right(Some("old")), Some("new")), Some("account-mismatch"))
    assertEquals(DeviceCredential.accountRefusal(Left("local-state-invalid"), Some("new")), Some("local-state-invalid"))
  }

  test("missing credential is first login; corrupt credential is refused without mutation") {
    val previous = PathUtil.dataRoot
    val temp = Files.createTempDirectory("local-account-owner")
    try
      PathUtil.setDataRoot(os.Path(temp, os.pwd))
      assertEquals(DeviceCredential.readAccountSubOnly.unsafeRunSync(), Right(None))
      val dir = temp.resolve("neblink")
      Files.createDirectory(dir)
      val file = dir.resolve("device.json")
      val bytes = "{not-json".getBytes("UTF-8")
      Files.write(file, bytes)
      assertEquals(DeviceCredential.readAccountSubOnly.unsafeRunSync(), Left("local-state-invalid"))
      assert(java.util.Arrays.equals(Files.readAllBytes(file), bytes))
      val listing = Files.list(dir)
      try assertEquals(listing.count(), 1L)
      finally listing.close()
      val payload =
        java.util.Base64.getUrlEncoder.withoutPadding().encodeToString("{\"sub\":\"same\"}".getBytes("UTF-8"))
      val credential = DeviceCredential(
        "https://example.invalid",
        "n",
        "d",
        "",
        Some(LogtoRefresh("", 0L, Some(s"header.$payload.signature")))
      )
      Files.writeString(file, credential.asJson.noSpaces)
      val account = DeviceCredential.readAccountSubOnly.unsafeRunSync()
      assertEquals(account, Right(Some("same")))
      assertEquals(DeviceCredential.accountRefusal(account, Some("same")), None)
      assertEquals(DeviceCredential.accountRefusal(account, Some("other")), Some("account-mismatch"))
    finally
      PathUtil.setDataRoot(previous)
      os.remove.all(os.Path(temp, os.pwd))
  }
end LocalAccountOwnershipSpec
