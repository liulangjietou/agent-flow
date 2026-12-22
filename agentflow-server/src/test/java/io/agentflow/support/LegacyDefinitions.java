package io.agentflow.support;

import io.agentflow.definition.DefinitionDeploymentPort;
import io.agentflow.definition.DefinitionDraftRepository;
import io.agentflow.definition.DefinitionModels.DefinitionDraft;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 还原发布检查收紧之前已经部署的流程版本，用于验证提交侧对历史版本的保护；新流程仍须走正式发布用例。
 * @author owlzhangfq@gmail.com
 */
public final class LegacyDefinitions {
    private LegacyDefinitions() { }

    /** 跳过当前发布检查，按首个版本保存并部署已落库的草稿。 */
    public static DefinitionDraft publish(ApplicationContext context, DefinitionDraft draft) {
        var repository = context.getBean(DefinitionDraftRepository.class);
        var deployment = context.getBean(DefinitionDeploymentPort.class);
        return new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).execute(status -> {
            draft.publish(draft.revision(), 1);
            var published = repository.save(draft);
            deployment.deploy(published);
            return published;
        });
    }
}
