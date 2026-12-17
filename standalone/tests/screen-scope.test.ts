import { expect, test } from "bun:test"
import { screenScope } from "../engine/screen-scope"

test("screen access is bound to the engine invocation rather than caller arguments", () => {
  expect(screenScope({ session_id: "ses_authorized_elsewhere", revision: "7", id: "0.1" }, "ses_actual"))
    .toEqual({ session_id: "ses_actual", revision: "7", id: "0.1" })
  expect(screenScope(null, "ses_actual")).toEqual({ session_id: "ses_actual" })
})
