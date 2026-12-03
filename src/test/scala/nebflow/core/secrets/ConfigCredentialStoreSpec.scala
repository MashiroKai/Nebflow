package nebflow.core.secrets

import munit.FunSuite

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

import scala.jdk.CollectionConverters.*

class ConfigCredentialStoreSpec extends FunSuite:

  test("mint and managed resolution repeat twenty times without exposing the value in the reference") {
    val root = os.temp.dir(prefix = "config-credential-")
    try
      for i <- 1 to 20 do
        val value = s"fixture-value-$i"
        val ref = ConfigCredentialStore.mint(root, value)
        assert(ref.startsWith("secret:config-"))
        assert(!ref.contains(value))
        val file = root / "secrets" / ref.stripPrefix("secret:")
        // 平台忠实读数（testsupport.FileModeView）：POSIX = 权限串集合；Windows =
        // owner-only DACL + 真开证明（CredentialFileAcl.windowsTight，mint 的 restrict
        // 腿装的 ACE）——证不出集合即空 ⇒ 断言照样红，不弱化。
        val tightOnWindows =
          nebflow.core.CredentialFileAcl.windowsTight(file.toNIO)
        assertEquals(
          if nebflow.core.CredentialFileAcl.isWindows(nebflow.core.CredentialFileAcl.currentOsName) then
            (if tightOnWindows then Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
             else Set.empty[PosixFilePermission]
          )
          else Files.getPosixFilePermissions(file.toNIO).asScala.toSet,
          Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        )
        var events = List.empty[(String, String)]
        val resolved =
          ConfigCredentialStore.resolve(root, ref, "test-reader", (who, key) => events = events :+ (who -> key))
        assertEquals(resolved, value)
        assertEquals(events, List("test-reader" -> ref))
        assertEquals(
          ConfigCredentialStore.resolve(root, value, "test-reader", (_, _) => fail("inline read audited")),
          value
        )
    finally os.remove.all(root)
    end try
  }

  test("invalid config references fail closed") {
    val root = os.temp.dir(prefix = "config-credential-invalid-")
    try
      intercept[IllegalArgumentException] {
        ConfigCredentialStore.resolve(root, "secret:config-../../escape", "test-reader", (_, _) => ())
      }
    finally os.remove.all(root)
  }
end ConfigCredentialStoreSpec
