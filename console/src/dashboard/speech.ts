/**
 * DB-008 / CV-007: the microphone button of the Ask screen.
 *
 * Browsers expose speech recognition as window.SpeechRecognition (standard)
 * or window.webkitSpeechRecognition (Chrome) — and only on localhost or
 * https. speechRecognitionCtor returns the constructor when the runtime has
 * one, and createMicButton builds a ui-button that listens on click and
 * streams what it hears to the screen: interim results update the question
 * box while the user is still speaking (interimResults is on so words appear
 * live when the browser supports it), and the final transcript arrives with
 * isFinal true, which is where the screen starts its correction countdown.
 * While listening the button reads 'Listening…' and clicking it again stops
 * recognition — the browser still delivers the final result and onend after
 * stop(), so the transcript of the cut-off phrase is kept. On a recognition
 * error the button simply stops listening. When recognition is unavailable
 * the button is still built (so the screen's layout never changes shape) but
 * carries hidden, which the spec asks for explicitly.
 *
 * Everything here is typed from scratch: the DOM lib does not include the
 * (still draft) SpeechRecognition interfaces, so minimal local ones are
 * declared and the globals are read through a narrow index signature.
 */

/** One recognised alternative of a spoken result. */
interface SpeechRecognitionAlternative {
  readonly transcript: string;
}

/** One recognised phrase, possibly not final yet. */
interface SpeechRecognitionResult {
  readonly isFinal: boolean;
  readonly length: number;
  item(index: number): SpeechRecognitionAlternative;
  [index: number]: SpeechRecognitionAlternative;
}

/** The result list of one utterance. */
interface SpeechRecognitionResultList {
  readonly length: number;
  item(index: number): SpeechRecognitionResult;
  [index: number]: SpeechRecognitionResult;
}

/** The result event recognition fires when it heard something. */
interface SpeechRecognitionEvent extends Event {
  readonly results: SpeechRecognitionResultList;
}

/** The subset of the SpeechRecognition API the mic button uses. */
interface SpeechRecognitionLike extends EventTarget {
  lang: string;
  interimResults: boolean;
  maxAlternatives: number;
  start(): void;
  stop(): void;
  onresult: ((event: SpeechRecognitionEvent) => void) | null;
  onerror: ((event: Event) => void) | null;
  onend: (() => void) | null;
}

type SpeechRecognitionCtor = new () => SpeechRecognitionLike;

/** The window shape this module reads; anything else is left untouched. */
type SpeechWindow = {
  SpeechRecognition?: SpeechRecognitionCtor;
  webkitSpeechRecognition?: SpeechRecognitionCtor;
};

/**
 * The recognition constructor of this runtime, or null when the browser
 * (or happy-dom) offers none — recognition is only available on localhost
 * or https anyway.
 */
export function speechRecognitionCtor(): SpeechRecognitionCtor | null {
  const scope = window as unknown as SpeechWindow;
  return scope.SpeechRecognition ?? scope.webkitSpeechRecognition ?? null;
}

/** True when the runtime can listen, so the mic button is worth showing. */
export function speechAvailable(): boolean {
  return speechRecognitionCtor() !== null;
}

/** The button labels: idle, and while recognition is running. */
const SPEAK_LABEL = "🎤 Speak";
const LISTENING_LABEL = "Listening…";

/**
 * The microphone ui-button. onTranscript receives the utterance as it is
 * heard: interim text with isFinal false (so words appear while speaking),
 * then the complete transcript with isFinal true. Clicking starts listening,
 * clicking again stops; on a recognition error it stops too. Hidden when
 * speech recognition is unavailable in this runtime.
 */
export function createMicButton(
  onTranscript: (transcript: string, isFinal: boolean) => void,
): HTMLElement {
  const button = document.createElement("ui-button");
  button.setAttribute("label", SPEAK_LABEL);
  button.setAttribute("variant", "secondary");
  button.setAttribute("data-action", "mic");

  const ctor = speechRecognitionCtor();
  if (ctor === null) {
    button.hidden = true;
    return button;
  }

  /** The recognition being listened with, or null while idle. */
  let active: SpeechRecognitionLike | null = null;

  /**
   * Puts the button back to its idle label. Only for the session that is
   * still active, so the onend of a stopped-and-replaced recognition can
   * never clobber a newer listening session.
   */
  function release(recognition: SpeechRecognitionLike): void {
    if (active === recognition) {
      active = null;
    }
    button.setAttribute("label", SPEAK_LABEL);
  }

  button.addEventListener("click", () => {
    if (active !== null) {
      // Pressing the mic while listening stops listening; the browser still
      // delivers the final result, so the transcript of what was said is kept.
      const recognition = active;
      release(recognition);
      recognition.stop();
      return;
    }
    const recognition = new ctor();
    active = recognition;
    button.setAttribute("label", LISTENING_LABEL);
    recognition.lang = "en-US";
    recognition.interimResults = true;
    recognition.maxAlternatives = 1;
    recognition.onresult = (event: SpeechRecognitionEvent) => {
      // The list accumulates across the utterance: the finals so far plus
      // whatever is still being heard form the whole sentence.
      let text = "";
      let final = true;
      for (let index = 0; index < event.results.length; index += 1) {
        const result = event.results[index];
        text += result[0]?.transcript ?? "";
        if (!result.isFinal) {
          final = false;
        }
      }
      const transcript = text.trim();
      if (transcript !== "") {
        onTranscript(transcript, final);
      }
    };
    recognition.onerror = (): void => {
      release(recognition);
      recognition.stop();
    };
    recognition.onend = (): void => {
      release(recognition);
    };
    recognition.start();
  });
  return button;
}
