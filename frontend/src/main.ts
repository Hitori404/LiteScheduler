import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import './styles/theme.css'
import { router } from './router'
import Console from './layouts/Console.vue'

createApp(Console).use(ElementPlus, { locale: zhCn }).use(router).mount('#app')
