/**
 * DB-008: the microphone button of the Ask screen.
 *
 * Browsers expose speech recognition as window.SpeechRecognition (standard)
 * or window.webkitSpeechRecognition (Chrome) — and only on localhost or
 * https. speechRecognitionCtor returns the constructor when the runtime has
 * one, and createMicButton builds a ui-button that, on click, listens once
 * and hands the final transcript to the screen, which fills the question box
 * and generates. When recognition is unavailable the button is still built
 * (so the screen's layout never changes shape) but carries hidden, which the
 * spec asks for explicitly.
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

/**
 * The microphone ui-button. onTranscript receives the final transcript once
 * one utterance was heard; on a recognition error it simply stops listening.
 * Hidden when speech recognition is unavailable in this runtime.
 */
export function createMicButton(
  onTranscript: (transcript: string) => void,
): HTMLElement {
  const button = document.createElement("ui-button");
  button.setAttribute("label", "🎤 Speak");
  button.setAttribute("variant", "secondary");
  button.setAttribute("data-action", "mic");

  const ctor = speechRecognitionCtor();
  if (ctor === null) {
    button.hidden = true;
    return button;
  }

  button.addEventListener("click", () => {
    const recognition = new ctor();
    recognition.lang = "en-US";
    recognition.interimResults = false;
    recognition.maxAlternatives = 1;
    recognition.onresult = (event: SpeechRecognitionEvent) => {
      const last = event.results[event.results.length - 1];
      const alternative = last?.[0];
      if (last?.isFinal && alternative !== undefined) {
        onTranscript(alternative.transcript);
      }
    };
    recognition.onerror = (): void => {
      recognition.stop();
    };
    recognition.start();
  });
  return button;
}
