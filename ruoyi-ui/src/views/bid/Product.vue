<template>
  <div class="bid-product">
    <el-input v-model.trim="model.productCode" maxlength="64" placeholder="产品编码，如 X1" aria-label="产品编码" />
    <el-input v-model.trim="model.productVersion" maxlength="64" placeholder="产品版本，如 3.2" aria-label="产品版本" />
  </div>
</template>
<script setup>
const model = defineModel({ required: true })
</script>
<style scoped>
.bid-product { display:grid; gap:10px; grid-template-columns:1fr 1fr; width:100%; min-width:0 }
</style>
