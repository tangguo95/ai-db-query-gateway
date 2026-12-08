import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from '../api/client'
import type { KubernetesCluster, ServerSummary } from '../api/types'
import KubernetesView from './KubernetesView.vue'
import ServersView from './ServersView.vue'

const toolbarCheckbox = '.batch-toolbar input[type="checkbox"]'
const toolbarButton = '.batch-toolbar button'

afterEach(() => vi.restoreAllMocks())

describe('批量测试并启用', () => {
  it('全选集群后逐项测试，保留部分失败的原因并刷新启用状态', async () => {
    const clusters: KubernetesCluster[] = ['甲', '乙', '丙'].map(name => ({
      id: name, name, context: 'test', namespaces: ['default'],
      allowContainerQuery: false, enabled: false, updatedAt: '2026-12-09'
    }))
    vi.spyOn(api, 'kubernetesClusters').mockImplementation(async () => clusters.slice())
    vi.spyOn(api, 'kubernetesResourceTypes').mockResolvedValue(['pods'])
    const test = vi.spyOn(api, 'testAndEnableKubernetes').mockImplementation(async (id) => {
      if (id === '乙') throw new Error('证书无效')
      const cluster = clusters.find(item => item.id === id)!
      cluster.enabled = true
      return { ...cluster }
    })
    const wrapper = mount(KubernetesView, { global: { plugins: [ElementPlus] } })
    try {
      await flushPromises()
      await wrapper.get('[aria-label="选择集群 甲"]').setValue(true)
      expect(wrapper.get<HTMLInputElement>(toolbarCheckbox).element.indeterminate).toBe(true)
      await wrapper.get(toolbarCheckbox).setValue(true)
      await wrapper.get(toolbarButton).trigger('click')
      await flushPromises()

      expect(test.mock.calls).toEqual([['甲'], ['乙'], ['丙']])
      expect(wrapper.get('[role="status"]').text()).toContain('通过 2 项，失败 1 项')
      const rows = wrapper.findAll('article')
      expect(rows[0].text()).toContain('已启用')
      expect(rows[1].text()).toContain('未启用')
      expect(rows[1].text()).toContain('证书无效')
      expect(rows[2].text()).toContain('已启用')
      await wrapper.get(toolbarCheckbox).setValue(false)
      expect(wrapper.get<HTMLButtonElement>(toolbarButton).element.disabled).toBe(true)
    } finally {
      wrapper.unmount()
    }
  })

  it('仅测试选中的服务器，并将返回未启用的结果计入失败', async () => {
    const servers: ServerSummary[] = ['甲', '乙', '丙'].map(name => ({
      id: name, name, enabled: false, fullAccess: false, updatedAt: '2026-12-09'
    }))
    vi.spyOn(api, 'servers').mockImplementation(async () => servers.slice())
    const test = vi.spyOn(api, 'testServer').mockImplementation(async (id) => {
      const server = servers.find(item => item.id === id)!
      server.enabled = id === '丙'
      server.lastTestMessage = server.enabled ? 'SSH 连接通过' : 'SSH 认证失败'
      return { ...server }
    })
    const wrapper = mount(ServersView, { global: { plugins: [ElementPlus] } })
    try {
      await flushPromises()
      await wrapper.get('[aria-label="选择服务器 甲"]').setValue(true)
      await wrapper.get('[aria-label="选择服务器 丙"]').setValue(true)
      await wrapper.get(toolbarButton).trigger('click')
      await flushPromises()

      expect(test.mock.calls).toEqual([['甲'], ['丙']])
      expect(wrapper.get('[role="status"]').text()).toContain('通过 1 项，失败 1 项')
      const rows = wrapper.findAll('article')
      expect(rows[0].text()).toContain('SSH 认证失败')
      expect(rows[1].text()).not.toContain('SSH 认证失败')
      expect(rows[2].text()).toContain('已启用')
    } finally {
      wrapper.unmount()
    }
  })
})
