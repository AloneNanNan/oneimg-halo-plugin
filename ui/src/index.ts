import { definePlugin } from '@halo-dev/ui-shared';
import SyncView from './SyncView.vue';

export default definePlugin({
  name: 'oneimg',
  components: {},
  extensionPoints: {
    'plugin:self:tabs:create': () => {
      return [
        {
          id: 'sync',
          label: '同步',
          component: SyncView,
        },
      ];
    },
  },
});
