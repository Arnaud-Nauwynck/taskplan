import { renderMarkdown } from './markdown';

const context = { plan: 'root', taskIds: ['taskplan-loz.4', 'taskplan-loz', '2026-12-22:1'] };

describe('renderMarkdown', () => {
  it('escapes author HTML so no markup comes through', () => {
    const html = renderMarkdown('<script>alert(1)</script> & "x"', context);
    expect(html).not.toContain('<script>');
    expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;x&quot;');
  });

  it('renders headings from h3 and keeps the level order', () => {
    expect(renderMarkdown('# One\n## Two\n###### Six', context)).toBe('<h3>One</h3>\n<h4>Two</h4>\n<h6>Six</h6>');
  });

  it('joins lines of a paragraph and separates paragraphs at blank lines', () => {
    expect(renderMarkdown('first\nline\n\nsecond', context)).toBe('<p>first<br>line</p>\n<p>second</p>');
  });

  it('renders bulleted and numbered lists, closing one before the next', () => {
    expect(renderMarkdown('- a\n* b\n1. c\n2) d', context)).toBe(
      '<ul>\n<li>a</li>\n<li>b</li>\n</ul>\n<ol>\n<li>c</li>\n<li>d</li>\n</ol>',
    );
  });

  it('renders fenced code without interpreting its content', () => {
    const html = renderMarkdown('```\n**not bold** <b>\n```', context);
    expect(html).toBe('<pre><code>**not bold** &lt;b&gt;</code></pre>');
  });

  it('renders inline code, bold and italic, and leaves code spans alone', () => {
    expect(renderMarkdown('use `**x**` with **bold** and *it*', context)).toBe(
      '<p>use <code>**x**</code> with <strong>bold</strong> and <em>it</em></p>',
    );
  });

  it('renders http and https links only', () => {
    expect(renderMarkdown('[docs](https://example.org/a?b=1)', context)).toContain(
      '<a href="https://example.org/a?b=1" rel="noopener noreferrer" target="_blank">docs</a>',
    );
    expect(renderMarkdown('[bad](javascript:alert(1))', context)).not.toContain('<a ');
  });

  it('links known task ids to their detail page, longest id first', () => {
    const html = renderMarkdown('See taskplan-loz.4 and taskplan-loz.', context);
    expect(html).toContain('<a class="task-link" href="/plans/root/task/taskplan-loz.4" data-task="taskplan-loz.4">taskplan-loz.4</a>');
    expect(html).toContain('<a class="task-link" href="/plans/root/task/taskplan-loz" data-task="taskplan-loz">taskplan-loz</a>.');
  });

  it('links day-based ids and leaves unknown ids and id prefixes as written', () => {
    const html = renderMarkdown('2026-12-22:1 and taskplan-loz.9 and xtaskplan-loz', context);
    expect(html).toContain('data-task="2026-12-22:1"');
    expect(html).not.toContain('data-task="taskplan-loz"');
    expect(html).not.toContain('data-task="taskplan-loz.9"');
  });

  it('does not put task links inside a link text', () => {
    const html = renderMarkdown('[taskplan-loz](https://example.org)', context);
    expect(html).not.toContain('data-task');
  });
});
