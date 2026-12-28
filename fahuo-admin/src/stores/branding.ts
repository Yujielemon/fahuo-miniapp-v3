import { ref } from 'vue'
import { defineStore } from 'pinia'
import { http } from '../api/http'
import type { ApiResponse } from '../api/types'

export interface Branding {
  systemName: string
  logoUrl: string | null
  updatedAt?: string | null
}

const DEFAULT_NAME = '发货管理系统'

export const useBrandingStore = defineStore('branding', () => {
  const systemName = ref(DEFAULT_NAME)
  const logoUrl = ref<string | null>(null)

  function apply(data: Branding): void {
    systemName.value = data.systemName || DEFAULT_NAME
    logoUrl.value = data.logoUrl || null
    document.title = systemName.value
    let link = document.querySelector<HTMLLinkElement>('link[rel="icon"]')
    if (!link) {
      link = document.createElement('link')
      link.rel = 'icon'
      document.head.appendChild(link)
    }
    link.href = logoUrl.value || '/favicon.svg'
  }

  async function loadAuthed(): Promise<void> {
    try {
      const { data } = await http.get<ApiResponse<Branding>>('/v1/system/settings/branding')
      if (data.code === 'SUCCESS') apply(data.data)
    } catch { /* keep default */ }
  }

  async function loadPublic(merchantCode?: string): Promise<void> {
    try {
      const { data } = await http.get<ApiResponse<Branding>>('/v1/system/branding/public', {
        params: merchantCode ? { merchantCode } : undefined,
      })
      if (data.code === 'SUCCESS') apply(data.data)
    } catch { /* keep default */ }
  }

  async function save(name: string, logo: File | null, removeLogo: boolean, onProgress?: (percent: number) => void): Promise<void> {
    const form = new FormData()
    form.append('systemName', name)
    if (logo) form.append('logo', logo)
    form.append('removeLogo', String(removeLogo))
    const { data } = await http.put<ApiResponse<Branding>>('/v1/system/settings/branding', form, {
      headers: { 'Content-Type': 'multipart/form-data' },
      onUploadProgress: (event) => {
        if (onProgress && event.total) onProgress(Math.min(100, Math.round((event.loaded / event.total) * 100)))
      },
    })
    if (data.code !== 'SUCCESS') throw new Error(data.message)
    apply(data.data)
  }

  return { systemName, logoUrl, apply, loadAuthed, loadPublic, save }
})
