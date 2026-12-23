/** What the Markdown of a task or comment can link to: the plan, and the ids of the tasks that exist. */
export interface MarkdownContext {
  plan: string;
  /** Only these ids are linked when they appear in the text. */
  taskIds: readonly string[];
}

/**
 * Renders the Markdown of a task (spec, output summary) or comment to HTML. A small subset is understood: headings,
 * paragraphs, bulleted and numbered lists, fenced and inline code, bold, italic, http(s) links, and task ids.
 *
 * Every character of the source is escaped before any markup is added, so the result holds no HTML from the author;
 * link targets are limited to http and https. The output is still meant for an HTML binding, which sanitizes it again.
 */
export function renderMarkdown(source: string, context: MarkdownContext): string {
  const taskPattern = taskIdPattern(context);
  const out: string[] = [];
  const paragraph: string[] = [];
  let list: 'ul' | 'ol' | null = null;

  const flushParagraph = (): void => {
    if (paragraph.length > 0) {
      out.push(`<p>${paragraph.map((line) => inline(line, context, taskPattern)).join('<br>')}</p>`);
      paragraph.length = 0;
    }
  };
  const closeList = (): void => {
    if (list !== null) {
      out.push(`</${list}>`);
      list = null;
    }
  };
  const openList = (kind: 'ul' | 'ol'): void => {
    if (list !== kind) {
      closeList();
      out.push(`<${kind}>`);
      list = kind;
    }
  };

  const lines = source.replace(/\r\n?/g, '\n').split('\n');
  for (let index = 0; index < lines.length; index++) {
    const line = lines[index];
    if (/^\s*```/.test(line)) {
      flushParagraph();
      closeList();
      const code: string[] = [];
      index++;
      while (index < lines.length && !/^\s*```/.test(lines[index])) {
        code.push(lines[index]);
        index++;
      }
      out.push(`<pre><code>${escapeHtml(code.join('\n'))}</code></pre>`);
      continue;
    }
    if (line.trim() === '') {
      flushParagraph();
      closeList();
      continue;
    }
    const heading = /^(#{1,6})\s+(.*)$/.exec(line);
    if (heading !== null) {
      flushParagraph();
      closeList();
      // Headings start at h3: the page already has its own h1 and h2.
      const level = Math.min(6, heading[1].length + 2);
      out.push(`<h${level}>${inline(heading[2], context, taskPattern)}</h${level}>`);
      continue;
    }
    const bullet = /^\s*[-*]\s+(.*)$/.exec(line);
    if (bullet !== null) {
      flushParagraph();
      openList('ul');
      out.push(`<li>${inline(bullet[1], context, taskPattern)}</li>`);
      continue;
    }
    const numbered = /^\s*\d+[.)]\s+(.*)$/.exec(line);
    if (numbered !== null) {
      flushParagraph();
      openList('ol');
      out.push(`<li>${inline(numbered[1], context, taskPattern)}</li>`);
      continue;
    }
    closeList();
    paragraph.push(line);
  }
  flushParagraph();
  closeList();
  return out.join('\n');
}

/** Escapes the characters that can open markup in HTML text or attributes. */
export function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

/** Path of a task's detail page in a plan. */
export function taskHref(plan: string, id: string): string {
  return `/plans/${plan}/task/${encodeURIComponent(id)}`;
}

/** Inline Markdown of one line: code spans are kept apart; the rest gets emphasis, links and task links. */
function inline(text: string, context: MarkdownContext, taskPattern: RegExp | null): string {
  // Splitting with a capture group puts the code spans at the odd indexes.
  return escapeHtml(text)
    .split(/`([^`]+)`/)
    .map((part, index) => (index % 2 === 1 ? `<code>${part}</code>` : prose(part, context, taskPattern)))
    .join('');
}

function prose(text: string, context: MarkdownContext, taskPattern: RegExp | null): string {
  const withMarkup = text
    .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, (_, label: string, url: string) => `<a href="${url}" rel="noopener noreferrer" target="_blank">${label}</a>`)
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/\*([^*\s][^*]*)\*/g, '<em>$1</em>');
  if (taskPattern === null) {
    return withMarkup;
  }
  // Task links go outside of existing anchors, so the text of a link stays as written.
  return withMarkup
    .split(/(<a [^>]*>.*?<\/a>)/)
    .map((part) =>
      part.startsWith('<a ')
        ? part
        : part.replace(taskPattern, (id) => `<a class="task-link" href="${taskHref(context.plan, unescapeHtml(id))}" data-task="${id}">${id}</a>`),
    )
    .join('');
}

/** Matches the known task ids as whole words, longest first so that a prefix never wins over the full id. */
function taskIdPattern(context: MarkdownContext): RegExp | null {
  const ids = [...new Set(context.taskIds)].filter((id) => id !== '').sort((a, b) => b.length - a.length);
  if (ids.length === 0) {
    return null;
  }
  const alternatives = ids.map((id) => escapeRegExp(escapeHtml(id))).join('|');
  return new RegExp(`(?<![\\w.:-])(?:${alternatives})(?![\\w:-]|\\.\\w)`, 'g');
}

function unescapeHtml(text: string): string {
  return text.replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
