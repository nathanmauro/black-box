package dev.nathan.sbaagentic.ask;

/** Masks credentials in one question or citation field before it enters the model prompt. */
@FunctionalInterface
public interface AskPromptRedactor {
    String redact(String field);
}
