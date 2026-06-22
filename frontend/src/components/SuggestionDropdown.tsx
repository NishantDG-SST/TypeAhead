import { Fragment } from "react";
import { Suggestion } from "@/types/Suggestion";

interface SuggestionDropdownProps {
  suggestions: Suggestion[];
  activeIndex: number;
  prefix: string;
  onSelect: (suggestion: Suggestion) => void;
}

/** Bold the portion of the suggestion that matches the typed prefix. */
function highlightPrefix(text: string, prefix: string) {
  const p = prefix.trim();
  if (p && text.toLowerCase().startsWith(p.toLowerCase())) {
    return (
      <Fragment>
        <strong>{text.slice(0, p.length)}</strong>
        {text.slice(p.length)}
      </Fragment>
    );
  }
  return text;
}

export function SuggestionDropdown({ suggestions, activeIndex, prefix, onSelect }: SuggestionDropdownProps) {
  if (suggestions.length === 0) {
    return null;
  }

  return (
    <ul className="dropdown" role="listbox">
      {suggestions.map((suggestion, index) => (
        <li key={suggestion.text} role="option" aria-selected={index === activeIndex}>
          <button
            type="button"
            className={`dropdown-item${index === activeIndex ? " active" : ""}`}
            onMouseDown={(e) => {
              e.preventDefault(); // keep input focus
              onSelect(suggestion);
            }}
          >
            <span className="dropdown-text">{highlightPrefix(suggestion.text, prefix)}</span>
            <span className="dropdown-count">{suggestion.count.toLocaleString()}</span>
          </button>
        </li>
      ))}
    </ul>
  );
}
