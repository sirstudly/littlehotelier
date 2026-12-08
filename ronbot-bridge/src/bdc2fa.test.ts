import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { parseBdc2faCode } from "./bdc2fa.js";
import { normalizeBdc2faChatId } from "./env.js";

describe("parseBdc2faCode", () => {
  it("accepts bare 4–8 digit codes", () => {
    assert.equal(parseBdc2faCode("123456"), "123456");
    assert.equal(parseBdc2faCode(" 9876 "), "9876");
    assert.equal(parseBdc2faCode("12345678"), "12345678");
  });

  it("accepts bdc-prefixed codes", () => {
    assert.equal(parseBdc2faCode("bdc 123456"), "123456");
    assert.equal(parseBdc2faCode("BDC:654321"), "654321");
    assert.equal(parseBdc2faCode("booking.com 111222"), "111222");
  });

  it("rejects non-codes", () => {
    assert.equal(parseBdc2faCode("hello"), null);
    assert.equal(parseBdc2faCode("123"), null);
    assert.equal(parseBdc2faCode("bdc please"), null);
    assert.equal(parseBdc2faCode(""), null);
    assert.equal(parseBdc2faCode(null), null);
  });
});

describe("normalizeBdc2faChatId", () => {
  it("strips a leading equals from dotenv typos", () => {
    assert.equal(
      normalizeBdc2faChatId("=120363412303517150@g.us"),
      "120363412303517150@g.us",
    );
    assert.equal(
      normalizeBdc2faChatId("120363412303517150@g.us"),
      "120363412303517150@g.us",
    );
  });
});
