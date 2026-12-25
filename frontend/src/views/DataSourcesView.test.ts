import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from '../api/client'
import type { DataSourceSummary } from '../api/types'
import DataSourcesView from './DataSourcesView.vue'

afterEach(() => vi.restoreAllMocks())

function sampleDataSources(): DataSourceSummary[] {
  return [
    {
      id: 'ds-enabled-mysql',
      name: '生产订单库',
      databaseType: 'MYSQL',
      readOnlyStatus: 'STRICT',
      enabled: true,
      allowCompatibility: true,
      detectedVersion: '8.0.36',
      timeoutSeconds: 10,
      maxRows: 500,
      riskMessage: '连接正常'
    },
    {
      id: 'ds-blocked-ob',
      name: '政企信创库',
      databaseType: 'OCEANBASE_ORACLE',
      readOnlyStatus: 'BLOCKED',
      enabled: false,
      allowCompatibility: true,
      detectedVersion: '4.2.1',
      timeoutSeconds: 15,
      maxRows: 500,
      riskMessage: 'VPN 断开导致连接超时'
    },
    {
      id: 'ds-unknown-drds',
      name: '历史账务库',
      databaseType: 'DRDS_MYSQL',
      readOnlyStatus: 'UNKNOWN',
      enabled: false,
      allowCompatibility: true,
      timeoutSeconds: 10,
      maxRows: 500
    }
  ]
}

describe('数据源筛选与批量连接复检', () => {
  it('按已隔离筛选并全选时，仅复检已隔离数据源而不触碰已启用数据源', async () => {
    const items = sampleDataSources()
    vi.spyOn(api, 'dataSources').mockImplementation(async () => ({
      items: items.map((item) => ({ ...item })),
      total: items.length
    }))
    const testSpy = vi.spyOn(api, 'testDataSource').mockImplementation(async (id) => {
      const target = items.find((item) => item.id === id)!
      if (id === 'ds-blocked-ob') {
        target.enabled = true
        target.readOnlyStatus = 'COMPATIBILITY'
        target.riskMessage = '连接已恢复'
        return {
          reachable: true,
          readOnlyStatus: 'COMPATIBILITY',
          enabled: true,
          databaseVersion: '4.2.1',
          message: '连接已恢复'
        }
      }
      target.enabled = false
      target.readOnlyStatus = 'BLOCKED'
      target.riskMessage = '目标库不可达'
      return {
        reachable: false,
        readOnlyStatus: 'BLOCKED',
        enabled: false,
        message: '目标库不可达'
      }
    })

    const wrapper = mount(DataSourcesView, { global: { plugins: [ElementPlus] } })
    try {
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(3)

      const disabledBtn = wrapper.findAll('.filter-pill').find((btn) => btn.text().includes('已隔离'))!
      await disabledBtn.trigger('click')
      await flushPromises()

      const visibleCards = wrapper.findAll('.source-card')
      expect(visibleCards).toHaveLength(2)
      expect(visibleCards.map((card) => card.find('h2').text())).toEqual(['政企信创库', '历史账务库'])

      await wrapper.get('.source-toolbar input[type="checkbox"]').setValue(true)
      expect(wrapper.get('.selection-count').text()).toContain('已选择 2 / 2 个')

      const batchButton = wrapper.findAll('.source-toolbar button').find((btn) => btn.text().includes('批量连接复检'))!
      await batchButton.trigger('click')
      await flushPromises()

      expect(testSpy.mock.calls.map(([id]) => id)).toEqual(['ds-blocked-ob', 'ds-unknown-drds'])
      // 恢复启用的政企信创库已移出“已隔离”列表，仅保留仍未通过的历史账务库。
      const remainingCards = wrapper.findAll('.source-card')
      expect(remainingCards).toHaveLength(1)
      expect(remainingCards[0].find('h2').text()).toBe('历史账务库')
    } finally {
      wrapper.unmount()
    }
  })

  it('切换筛选条件时自动清理已隐藏项的勾选，避免误复检', async () => {
    const items = sampleDataSources()
    vi.spyOn(api, 'dataSources').mockResolvedValue({ items, total: items.length })
    const testSpy = vi.spyOn(api, 'testDataSource').mockResolvedValue({
      reachable: true,
      readOnlyStatus: 'STRICT',
      enabled: true
    })

    const wrapper = mount(DataSourcesView, { global: { plugins: [ElementPlus] } })
    try {
      await flushPromises()
      await wrapper.get('[aria-label="选择数据源 生产订单库"]').setValue(true)
      expect(wrapper.get('.selection-count').text()).toContain('已选择 1 / 3 个')

      const disabledBtn = wrapper.findAll('.filter-pill').find((btn) => btn.text().includes('已隔离'))!
      await disabledBtn.trigger('click')
      await flushPromises()

      expect(wrapper.get('.selection-count').text()).toContain('已选择 0 / 2 个')
      const batchButton = wrapper.findAll('.source-toolbar button').find((btn) => btn.text().includes('批量连接复检'))!
      expect((batchButton.element as HTMLButtonElement).disabled).toBe(true)
      expect(testSpy).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })

  it('支持按关键词与数据库类型组合筛选，并在无匹配时支持重置', async () => {
    const items = sampleDataSources()
    vi.spyOn(api, 'dataSources').mockResolvedValue({ items, total: items.length })

    const wrapper = mount(DataSourcesView, { global: { plugins: [ElementPlus] } })
    try {
      await flushPromises()

      const selectComponent = wrapper.findComponent({ name: 'ElSelect' })
      selectComponent.vm.$emit('update:modelValue', 'OCEANBASE_ORACLE')
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(1)
      expect(wrapper.get('.source-card h2').text()).toBe('政企信创库')

      selectComponent.vm.$emit('update:modelValue', '')
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(3)

      const keywordInput = wrapper.get('.filter-keyword-input input')
      await keywordInput.setValue('vpn')
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(1)
      expect(wrapper.get('.source-card h2').text()).toBe('政企信创库')

      const enabledBtn = wrapper.findAll('.filter-pill').find((btn) => btn.text().includes('已启用'))!
      await enabledBtn.trigger('click')
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(0)
      expect(wrapper.get('.filter-empty').text()).toContain('没有符合筛选条件的数据源')

      const resetBtn = wrapper.get('.filter-empty button')
      await resetBtn.trigger('click')
      await flushPromises()
      expect(wrapper.findAll('.source-card')).toHaveLength(3)
    } finally {
      wrapper.unmount()
    }
  })
})
