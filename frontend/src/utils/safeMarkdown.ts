/**
 * 零依赖安全 Markdown 渲染：全文先严格 HTML 转义，再解析受控的块级/行内格式，
 * 彻底免疫 <script> / <img onerror> / <iframe> / javascript: 等 XSS 载荷。
 */
function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function renderInline(text: string): string {
  // 仅对已转义安全文本处理行内格式；代码优先匹配，避免代码里的星号被误加粗
  return text.replace(/`([^`\n]+)`|\*\*([^*\n]+?)\*\*/g, (_match, code: string | undefined, bold: string | undefined) => {
    if (code !== undefined) return `<code>${code}</code>`
    return `<strong>${bold ?? ''}</strong>`
  })
}

export function renderSafeMarkdown(raw: string): string {
  if (!raw || typeof raw !== 'string') return ''
  const escaped = escapeHtml(raw).replace(/\r\n/g, '\n')
  const lines = escaped.split('\n')
  const out: string[] = []
  let paragraphs: string[] = []
  let unordered: string[] = []
  let ordered: string[] = []

  const flushParagraph = () => {
    if (!paragraphs.length) return
    out.push(`<p class="md-p">${paragraphs.map(renderInline).join('<br>')}</p>`)
    paragraphs = []
  }
  const flushUnordered = () => {
    if (!unordered.length) return
    out.push(`<ul class="md-list">${unordered.map((item) => `<li>${item}</li>`).join('')}</ul>`)
    unordered = []
  }
  const flushOrdered = () => {
    if (!ordered.length) return
    out.push(`<ol class="md-list">${ordered.map((item) => `<li>${item}</li>`).join('')}</ol>`)
    ordered = []
  }
  const flushAll = () => {
    flushParagraph()
    flushUnordered()
    flushOrdered()
  }

  for (const rawLine of lines) {
    const line = rawLine.trim()
    if (!line) {
      flushAll()
      continue
    }
    const heading = line.match(/^#{1,3}\s+(.+)$/)
    if (heading) {
      flushAll()
      out.push(`<p class="md-heading">${renderInline(heading[1])}</p>`)
      continue
    }
    const unorderedItem = line.match(/^[-*•]\s+(.+)$/)
    if (unorderedItem) {
      flushParagraph()
      flushOrdered()
      unordered.push(renderInline(unorderedItem[1]))
      continue
    }
    const orderedItem = line.match(/^\d+[.)、]\s+(.+)$/)
    if (orderedItem) {
      flushParagraph()
      flushUnordered()
      ordered.push(renderInline(orderedItem[1]))
      continue
    }
    flushUnordered()
    flushOrdered()
    paragraphs.push(line)
  }
  flushAll()
  return out.join('')
}
