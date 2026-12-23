import test from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { compileScript, parse } from 'vue/compiler-sfc'

const source = new URL('../src/', import.meta.url)
const files = ['App.vue', ...readdirSync(new URL('components/', source)).filter(name => name.endsWith('.vue')).map(name => 'components/' + name)]

// 模板中没有导入的组件不会报构建错误，只会在页面上消失，因此逐个核对。
test('页面模板使用的每个组件都已导入', () => {
  const missing = []
  for (const file of files) {
    const { descriptor } = parse(readFileSync(new URL(file, source), 'utf8'), { filename: file })
    if (!descriptor.scriptSetup || !descriptor.template) continue
    const code = compileScript(descriptor, { id: file, inlineTemplate: true }).content
    for (const [, name] of code.matchAll(/_resolveComponent\("([^"]+)"(?!, true)/g)) missing.push(`${file}: ${name}`)
  }
  assert.ok(files.length > 50); assert.deepEqual(missing, [])
})
