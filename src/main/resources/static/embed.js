// 网页嵌入：<script src="https://平台地址/embed.js" data-code="分享链接编号" defer></script>
// 右下角出现聊天按钮，点开是分享链接的聊天页。样式放在 Shadow DOM 里，不影响客户网站。
(() => {
  const script = document.currentScript
  const code = script?.dataset.code
  if (!code || !script.src) return
  const src = new URL('/chat/' + encodeURIComponent(code), script.src).href
  const side = script.dataset.side === 'left' ? 'left' : 'right'
  const color = script.dataset.color || '#2f6bff'

  const host = document.createElement('div')
  const root = host.attachShadow({ mode: 'open' })
  const style = document.createElement('style')
  style.textContent = `
    button { position: fixed; inset-block-end: 20px; inset-inline-${side === 'left' ? 'start' : 'end'}: 20px;
      z-index: 2147483000; inline-size: 56px; block-size: 56px; border: 0; border-radius: 50%; color: #fff;
      cursor: pointer; font-size: 24px; box-shadow: 0 8px 24px rgb(0 0 0 / .22); }
    button:focus-visible { outline: 3px solid #fff; outline-offset: -6px; }
    iframe { position: fixed; inset-block-end: 88px; inset-inline-${side === 'left' ? 'start' : 'end'}: 20px;
      z-index: 2147483000; inline-size: min(400px, calc(100vw - 40px)); block-size: min(640px, calc(100dvh - 110px));
      border: 1px solid rgb(0 0 0 / .08); border-radius: 16px; background: #fff;
      box-shadow: 0 16px 48px rgb(0 0 0 / .2); }
    iframe[hidden] { display: none; }`
  const button = document.createElement('button')
  button.type = 'button'
  button.style.background = color
  const frame = document.createElement('iframe')
  frame.hidden = true
  frame.title = '在线对话'
  frame.allow = 'clipboard-write'

  const show = open => {
    // 第一次打开才加载聊天页
    if (open && !frame.src) frame.src = src
    frame.hidden = !open
    button.textContent = open ? '✕' : '💬'
    button.setAttribute('aria-label', open ? '关闭对话' : '打开对话')
    button.setAttribute('aria-expanded', String(open))
  }
  button.addEventListener('click', () => show(frame.hidden))
  root.addEventListener('keydown', e => { if (e.key === 'Escape') show(false) })
  show(false)
  root.append(style, frame, button)
  document.body.append(host)
})()
