import { createRenderer, nextTick } from 'vue'

export const nodes = node => [node, ...node.children.flatMap(nodes)]
export const text = node => [node.text ?? '', ...node.children.map(text)].join('')
export const settle = async () => { for (let i = 0; i < 6; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() } }

/** 最小渲染环境：运行真实模板、指令和焦点逻辑，不依赖浏览器。使用后必须 close，避免影响同进程其他用例。 */
export function renderHost() {
  const previous = { document: globalThis.document, Document: globalThis.Document, ShadowRoot: globalThis.ShadowRoot }
  const document = { activeElement: null, addEventListener() {}, removeEventListener() {} }
  // 输入框指令按这两个类型判断焦点所在的文档。
  globalThis.document = document; globalThis.Document ??= class {}; globalThis.ShadowRoot ??= class {}
  const element = tag => ({ tag, tagName: tag.toUpperCase(), children: [], props: {}, listeners: {}, parent: null, text: '', value: '', style: {}, dataset: {},
    get isConnected() { return true }, addEventListener(kind, handler) { this.listeners[kind] = handler }, removeEventListener(kind) { delete this.listeners[kind] },
    get options() { return nodes(this).filter(node => node.tag === 'option') }, querySelector: () => null, querySelectorAll() { return [] }, scrollIntoView() {}, contains: () => true,
    closest: () => null, getRootNode: () => document, matches() { return !!this.props.disabled }, focus() { document.activeElement = this } })
  const body = document.body = element('body'), root = element('root')
  const remove = node => { if (node.parent) { node.parent.children.splice(node.parent.children.indexOf(node), 1); node.parent = null } }
  const insert = (node, parent, anchor) => { remove(node); node.parent = parent; const index = parent.children.indexOf(anchor); parent.children.splice(index < 0 ? parent.children.length : index, 0, node) }
  const renderer = createRenderer({ createElement: element, createText: value => ({ ...element('#text'), text: value }), createComment: () => element('#comment'), insert, remove,
    insertStaticContent(content, parent, anchor) { const node = { ...element('#static'), text: content }; insert(node, parent, anchor); return [node, node] },
    parentNode: node => node.parent, nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null, querySelector: () => body,
    patchProp(node, key, old, value) { node.props[key] = value; if (key === 'value') node.value = value },
    setText: (node, value) => { node.text = value }, setElementText: (node, value) => { node.text = value; node.children = [] } })
  let app = null, instance = null
  const find = (name, node = instance.$.subTree) => {
    if (!node) return null
    if (node.component) return (node.component.type.name ?? node.component.type.__name) === name ? node.component : find(name, node.component.subTree)
    for (const child of Array.isArray(node.children) ? node.children : []) { const found = typeof child === 'object' && find(name, child); if (found) return found }
    return null
  }
  return { document, body, root, find,
    mount(component) { app = renderer.createApp(component); instance = app.mount(root); return instance },
    button(label, within = root) { const found = nodes(within).find(node => node.tag === 'button' && text(node).trim().startsWith(label)); if (!found) throw new Error('Missing button: ' + label); return found },
    async press(node) { document.activeElement = node; node.props.onClick(); await settle() },
    close() { app?.unmount(); Object.assign(globalThis, previous) } }
}
