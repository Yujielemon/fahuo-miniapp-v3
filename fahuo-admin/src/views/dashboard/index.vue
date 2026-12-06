<script setup lang="ts">
import { computed } from 'vue'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()

const today = computed(() =>
  new Intl.DateTimeFormat('zh-CN', {
    dateStyle: 'full',
  }).format(new Date())
)

const statistics = [
  {
    title: '今日订单',
    value: '--',
    description: '等待订单统计接口',
  },
  {
    title: '待发货订单',
    value: '--',
    description: '等待发货管理接口',
  },
  {
    title: '今日营业额',
    value: '--',
    description: '等待财务统计接口',
  },
  {
    title: '库存预警',
    value: '--',
    description: '等待库存预警接口',
  },
]
</script>

<template>
  <div class="dashboard">
    <div class="welcome-section">
      <div>
        <h2>欢迎回来，{{ auth.user?.displayName || '管理员' }}</h2>
        <p>{{ today }} · 祝您工作顺利</p>
      </div>

      <el-tag type="success" effect="light">
        管理员已登录
      </el-tag>
    </div>

    <el-row :gutter="18" class="statistics-row">
      <el-col
        v-for="item in statistics"
        :key="item.title"
        :xs="24"
        :sm="12"
        :xl="6"
      >
        <el-card shadow="hover" class="statistics-card">
          <div class="statistics-title">
            {{ item.title }}
          </div>

          <div class="statistics-value">
            {{ item.value }}
          </div>

          <div class="statistics-description">
            {{ item.description }}
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="18" class="content-row">
      <el-col :xs="24" :lg="16">
        <el-card shadow="never" class="content-card">
          <template #header>
            <div class="card-header">
              <strong>经营数据概览</strong>
              <el-tag type="info" size="small">待接入</el-tag>
            </div>
          </template>

          <el-empty
            description="订单、销售及发货统计接口尚未接入"
            :image-size="110"
          />
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="8">
        <el-card shadow="never" class="content-card">
          <template #header>
            <strong>账号信息</strong>
          </template>

          <div class="account-info">
            <div>
              <span>管理员账号</span>
              <strong>{{ auth.user?.username || '--' }}</strong>
            </div>

            <div>
              <span>显示名称</span>
              <strong>{{ auth.user?.displayName || '--' }}</strong>
            </div>

            <div>
              <span>商家 ID</span>
              <strong>{{ auth.user?.merchantId ?? '--' }}</strong>
            </div>

            <div>
              <span>角色数量</span>
              <strong>{{ auth.user?.roles.length ?? 0 }}</strong>
            </div>

            <div>
              <span>权限数量</span>
              <strong>{{ auth.user?.permissions.length ?? 0 }}</strong>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="content-card development-card">
      <template #header>
        <strong>系统建设进度</strong>
      </template>

      <el-alert
        title="前端基础框架已建立"
        description="当前已完成管理员登录、JWT 认证框架、路由保护及后台主布局。后续将逐步接入商品、客户、订单、发货、仓库、财务等业务模块。"
        type="success"
        :closable="false"
        show-icon
      />
    </el-card>
  </div>
</template>

<style scoped lang="scss">
.dashboard {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.welcome-section {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;

  h2 {
    margin: 0 0 8px;
    color: #273449;
    font-size: 23px;
  }

  p {
    margin: 0;
    color: #8b97a8;
    font-size: 13px;
  }
}

.statistics-row,
.content-row {
  row-gap: 18px;
}

.statistics-card {
  min-height: 150px;
  border: none;
}

.statistics-title {
  color: #8290a3;
  font-size: 14px;
}

.statistics-value {
  margin: 18px 0 12px;
  color: #34435a;
  font-size: 30px;
  font-weight: 700;
}

.statistics-description {
  color: #a1aab7;
  font-size: 12px;
}

.content-card {
  height: 100%;
  border: none;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.account-info {
  display: flex;
  flex-direction: column;

  div {
    display: flex;
    justify-content: space-between;
    padding: 14px 0;
    border-bottom: 1px solid #f0f2f5;
    font-size: 13px;
  }

  span {
    color: #8793a4;
  }

  strong {
    color: #34435a;
  }
}

.development-card {
  min-height: 120px;
}
</style>
