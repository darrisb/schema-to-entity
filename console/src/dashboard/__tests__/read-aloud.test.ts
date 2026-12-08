import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import type { DashboardSpec, DashboardWidget } from "../../api/types.js";
import {
  buildSpeech,
  createReadAloudButton,
  type SpeechSynthesisLike,
  type SpeechUtterance,
} from "../read-aloud.js";

installDom();

/** A table widget for the id: only the id matters to the speech text. */
function widget(id: string): DashboardWidget {
  return {
    id,
    type: "table",
    title: `Widget ${id}`,
    description: null,
    entity: "demo:users",
    groupBy: [],
    metrics: [],
    filters: {},
    fields: ["id"],
    sort: null,
    limit: null,
    x: null,
    y: [],
    format: null,
  };
}

const SPEC: DashboardSpec = {
  title: "Revenue overview",
  widgets: [widget("w1"), widget("w2"), widget("w3")],
};

test("buildSpeech joins the title and every summary", () => {
  const speech = buildSpeech(SPEC, {
    w1: "Total revenue is 412,500.00 dollars.",
    w2: "Revenue by month peaks in March at 98,000.00 dollars.",
    w3: "The table lists the 5 top invoices.",
  });
  assert.equal(
    speech,
    "Revenue overview. Total revenue is 412,500.00 dollars. " +
      "Revenue by month peaks in March at 98,000.00 dollars. " +
      "The table lists the 5 top invoices.",
  );
});

test("buildSpeech keeps the numbers exactly as the summaries wrote them", () => {
  const speech = buildSpeech(SPEC, { w1: "Total: 412500.42 over 1,231 invoices." });
  assert.ok(speech.includes("412500.42"), "decimals are read as written");
  assert.ok(speech.includes("1,231"), "grouped digits are read as written");
});

test("buildSpeech follows the widget order, not the map order, and skips blanks", () => {
  const speech = buildSpeech(SPEC, {
    w3: "The table lists the 5 top invoices.",
    w1: "Total revenue is 100.",
    w2: "   ",
  });
  assert.equal(
    speech,
    "Revenue overview. Total revenue is 100. The table lists the 5 top invoices.",
    "w3 reads after w1 because the spec has that order, the blank w2 adds nothing",
  );
});

test("buildSpeech without summaries reads just the title", () => {
  assert.equal(buildSpeech(SPEC, {}), "Revenue overview.");
});

test("buildSpeech with neither title nor summaries is empty", () => {
  const blank: DashboardSpec = { title: "  ", widgets: [widget("w1")] };
  assert.equal(buildSpeech(blank, {}), "");
});

/**
 * A SpeechSynthesis stand-in: speak() reports the utterance and keeps the
 * line busy, cancel() frees it — exactly the state the button reads. The
 * spoken utterances are recorded so tests can finish or fail them the way
 * the browser would when a reading ends on its own.
 */
function fakeSynthesis(): {
  synthesis: SpeechSynthesisLike;
  spoken: string[];
  utterances: SpeechUtterance[];
  readonly cancelCount: number;
  readonly speakCount: number;
} {
  const spoken: string[] = [];
  const utterances: SpeechUtterance[] = [];
  const counts = { cancelCount: 0, speakCount: 0 };
  let reading = false;
  const synthesis: SpeechSynthesisLike = {
    get speaking(): boolean {
      return reading;
    },
    get pending(): boolean {
      return false;
    },
    speak: (utterance: SpeechUtterance): void => {
      spoken.push(utterance.text);
      utterances.push(utterance);
      counts.speakCount += 1;
      reading = true;
    },
    cancel: (): void => {
      counts.cancelCount += 1;
      reading = false;
    },
  };
  return {
    synthesis,
    spoken,
    utterances,
    get cancelCount(): number {
      return counts.cancelCount;
    },
    get speakCount(): number {
      return counts.speakCount;
    },
  };
}

/** The module builds a ui-button, so the fake needs a document to build on. */
function mountButton(getText: () => string, synthesis: SpeechSynthesisLike | null) {
  const built = createReadAloudButton(getText, synthesis);
  if (built === null) {
    return null;
  }
  document.body.appendChild(built.button);
  return built;
}

test("createReadAloudButton is null without a speech synthesis", () => {
  assert.equal(mountButton(() => "Revenue overview.", null), null);
});

test("the button starts hidden and speaks the current text when pressed", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview. Total revenue is 100.", fake.synthesis);
  assert.ok(built, "the button exists with a synthesis");
  assert.equal(built.button.hidden, true, "it waits for the screen to have summaries");
  assert.equal(built.button.getAttribute("label"), "Read aloud");

  built.button.click();
  assert.deepEqual(fake.spoken, ["Revenue overview. Total revenue is 100."]);
  assert.equal(
    built.button.getAttribute("label"),
    "Stop",
    "while speaking, the button offers to stop",
  );
});

test("pressing Stop cancels the reading and returns to 'Read aloud'", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview.", fake.synthesis);
  assert.ok(built);

  built.button.click();
  assert.equal(fake.speakCount, 1);
  built.button.click();
  assert.equal(fake.cancelCount, 1, "the second press stops the speech");
  assert.equal(fake.speakCount, 1, "it does not start a new reading");
  assert.equal(built.button.getAttribute("label"), "Read aloud");
});

test("a press with nothing to say speaks nothing", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "", fake.synthesis);
  assert.ok(built);

  built.button.click();
  assert.equal(fake.speakCount, 0);
  assert.equal(
    built.button.getAttribute("label"),
    "Read aloud",
    "the button never enters the Stop state",
  );
});

test("stop() cancels a running reading for the screen", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview.", fake.synthesis);
  assert.ok(built);

  built.button.click();
  built.stop();
  assert.equal(fake.cancelCount, 1);
  assert.equal(built.button.getAttribute("label"), "Read aloud");

  built.stop();
  assert.equal(fake.cancelCount, 1, "stopping an idle reading cancels nothing");
});

/** Runs an utterance's end handler, the way the browser does when it finishes. */
function fireEnd(utterance: SpeechUtterance | undefined): void {
  const onend = utterance?.onend;
  assert.ok(onend, "the module attaches an end handler to the utterance");
  onend();
}

test("a reading that finishes on its own returns the label to 'Read aloud'", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview.", fake.synthesis);
  assert.ok(built);

  built.button.click();
  assert.equal(built.button.getAttribute("label"), "Stop");
  fireEnd(fake.utterances[0]);
  assert.equal(
    built.button.getAttribute("label"),
    "Read aloud",
    "nothing is being read, so the button is idle again",
  );
});

test("an utterance that errors also returns the label to 'Read aloud'", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview.", fake.synthesis);
  assert.ok(built);

  built.button.click();
  const onerror = fake.utterances[0]?.onerror;
  assert.ok(onerror, "the module attaches an error handler to the utterance");
  onerror();
  assert.equal(built.button.getAttribute("label"), "Read aloud");
});

test("a late end from a cancelled reading does not idle a newer reading", () => {
  const fake = fakeSynthesis();
  const built = mountButton(() => "Revenue overview.", fake.synthesis);
  assert.ok(built);

  built.button.click();
  built.button.click(); // stop the first reading
  built.button.click(); // start a second one
  assert.equal(fake.speakCount, 2);

  fireEnd(fake.utterances[0]);
  assert.equal(
    built.button.getAttribute("label"),
    "Stop",
    "the cancelled first reading's queued event changes nothing",
  );
  fireEnd(fake.utterances[1]);
  assert.equal(built.button.getAttribute("label"), "Read aloud");
});

/**
 * The browser path: startAsk and createReadAloudButton default to
 * window.speechSynthesis, and utterances are built with the global
 * SpeechSynthesisUtterance. happy-dom has neither, so this test installs
 * both the way a browser would and then takes them away again.
 */
test("the default synthesis and utterance come from the window", () => {
  const scope = window as unknown as {
    speechSynthesis?: SpeechSynthesisLike;
    SpeechSynthesisUtterance?: new (text: string) => SpeechUtterance;
  };
  assert.equal(scope.speechSynthesis, undefined, "happy-dom speaks for nothing");

  const spoken: string[] = [];
  let cancelCount = 0;
  let reading = false;
  class Utterance implements SpeechUtterance {
    text: string;
    constructor(text: string) {
      this.text = text;
    }
  }
  scope.SpeechSynthesisUtterance = Utterance;
  scope.speechSynthesis = {
    get speaking(): boolean {
      return reading;
    },
    get pending(): boolean {
      return false;
    },
    speak: (utterance: SpeechUtterance): void => {
      assert.ok(utterance instanceof Utterance, "a real utterance is spoken");
      spoken.push(utterance.text);
      reading = true;
    },
    cancel: (): void => {
      cancelCount += 1;
      reading = false;
    },
  };

  try {
    const built = createReadAloudButton(() => "Revenue overview. Total is 7.");
    assert.ok(built, "the window's synthesis is picked up without injection");
    document.body.appendChild(built.button);
    built.button.click();
    assert.deepEqual(spoken, ["Revenue overview. Total is 7."]);
    built.button.click();
    assert.equal(cancelCount, 1, "the second press stops through the window API");
  } finally {
    delete scope.speechSynthesis;
    delete scope.SpeechSynthesisUtterance;
  }
});
