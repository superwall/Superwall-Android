package com.superwall.sdk.config

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.assignment.Assignment
import com.superwall.sdk.models.assignment.ConfirmableAssignment
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.config.PreloadingDisabled
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.product.CrossplatformProduct
import com.superwall.sdk.models.product.ProductItem
import com.superwall.sdk.models.triggers.*
import com.superwall.sdk.paywall.presentation.rule_logic.expression_evaluator.ExpressionEvaluating
import java.util.*

object ConfigLogic {
    sealed class TriggerRuleError : Exception() {
        object NoVariantsFound : TriggerRuleError()

        object InvalidState : TriggerRuleError()
    }

    data class AssignmentOutcome(
        val confirmed: Map<ExperimentID, Experiment.Variant>,
        val unconfirmed: Map<ExperimentID, Experiment.Variant>,
    )

    @Throws(TriggerRuleError::class)
    fun chooseVariant(
        variants: List<VariantOption>,
        randomiser: (IntRange) -> Int = { it.random() },
    ): Experiment.Variant {
        if (variants.isEmpty()) {
            throw TriggerRuleError.NoVariantsFound
        }

        if (variants.size == 1) {
            val variant = variants.first()
            return Experiment.Variant(
                id = variant.id,
                type = variant.type,
                paywallId = variant.paywallId,
            )
        }

        val variantSum = variants.sumOf { it.percentage }

        // All variants at 0% (or invalid, negative percentages): choose a random one, as iOS does.
        if (variantSum <= 0) {
            val randomVariantIndex = randomiser(0 until variants.size)
            val variant = variants[randomVariantIndex]
            return Experiment.Variant(
                id = variant.id,
                type = variant.type,
                paywallId = variant.paywallId,
            )
        }

        // Choose a random threshold within the total sum.
        val randomTreshold = randomiser(0 until variantSum)
        var cumulativeSum = 0

        // Iterate through variants and return the first that crosses the threshold.
        for (variant in variants) {
            cumulativeSum += variant.percentage

            if (randomTreshold < cumulativeSum) {
                return Experiment.Variant(
                    id = variant.id,
                    type = variant.type,
                    paywallId = variant.paywallId,
                )
            }
        }

        throw TriggerRuleError.InvalidState
    }

    fun getRulesPerCampaign(triggers: Set<Trigger>): Set<List<TriggerRule>> {
        val groupIds: MutableSet<String> = mutableSetOf()
        val groupedTriggerRules: MutableSet<List<TriggerRule>> = mutableSetOf()
        for (trigger in triggers) {
            val firstRule = trigger.rules.firstOrNull() ?: continue
            val groupId = firstRule.experiment.groupId

            if (groupIds.contains(groupId)) {
                continue
            }

            groupIds.add(groupId)
            groupedTriggerRules.add(trigger.rules)
        }
        Logger.debug(
            LogLevel.debug,
            LogScope.configManager,
            "!!! groupedTriggerRules",
        )
        Logger.debug(
            LogLevel.debug,
            LogScope.configManager,
            groupedTriggerRules.toString(),
        )
        return groupedTriggerRules
    }

    // Rest of the methods are converted similarly...
    fun chooseAssignments(
        fromTriggers: Set<Trigger>,
        confirmedAssignments: Map<ExperimentID, Experiment.Variant>,
        // Kept while their variant still exists: a user keeps the variant they were first given.
        unconfirmedAssignments: Map<ExperimentID, Experiment.Variant> = emptyMap(),
    ): AssignmentOutcome {
        val previouslyUnconfirmed = unconfirmedAssignments
        var confirmedAssignments = confirmedAssignments.toMutableMap()
        var unconfirmedAssignments: MutableMap<ExperimentID, Experiment.Variant> = mutableMapOf()

        val groupedTriggerRules = getRulesPerCampaign(fromTriggers)

        for (ruleGroup in groupedTriggerRules) {
            for (rule in ruleGroup) {
                val availableVariantIds =
                    rule.experiment.variants
                        .map { it.id }
                        .toSet()

                val confirmedVariant = confirmedAssignments[rule.experiment.id]
                if (confirmedVariant != null) {
                    if (!availableVariantIds.contains(confirmedVariant.id)) {
                        val variant =
                            try {
                                chooseVariant(rule.experiment.variants)
                            } catch (e: TriggerRuleError) {
                                confirmedAssignments.remove(rule.experiment.id)
                                continue
                            }
                        unconfirmedAssignments[rule.experiment.id] = variant
                        confirmedAssignments.remove(rule.experiment.id)
                    }
                } else {
                    // As the config has it now, in case its paywall changed.
                    val kept =
                        previouslyUnconfirmed[rule.experiment.id]?.let { previous ->
                            rule.experiment.variants.firstOrNull { it.id == previous.id }?.toVariant()
                        }
                    val variant =
                        kept ?: try {
                            chooseVariant(rule.experiment.variants)
                        } catch (e: TriggerRuleError) {
                            continue
                        }
                    unconfirmedAssignments[rule.experiment.id] = variant
                }
            }
        }

        return AssignmentOutcome(
            confirmed = confirmedAssignments,
            unconfirmed = unconfirmedAssignments,
        )
    }

    fun move(
        newAssignment: ConfirmableAssignment,
        unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>,
        confirmedAssignments: Map<ExperimentID, Experiment.Variant>,
    ): AssignmentOutcome {
        val confirmedAssignments = confirmedAssignments.toMutableMap()
        confirmedAssignments[newAssignment.experimentId] = newAssignment.variant

        val unconfirmedAssignments = unconfirmedAssignments.toMutableMap()
        unconfirmedAssignments.remove(newAssignment.experimentId)

        return AssignmentOutcome(
            confirmed = confirmedAssignments,
            unconfirmed = unconfirmedAssignments,
        )
    }

    fun filterTriggers(
        triggers: Set<Trigger>,
        preloadingDisabled: PreloadingDisabled,
    ): Set<Trigger> =
        if (preloadingDisabled.all) {
            emptySet()
        } else {
            triggers.filterNot { preloadingDisabled.triggers.contains(it.eventName) }.toSet()
        }

    fun transferAssignmentsFromServerToDisk(
        assignments: List<Assignment>,
        triggers: Set<Trigger>,
        confirmedAssignments: Map<ExperimentID, Experiment.Variant>,
        unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>,
    ): AssignmentOutcome {
        var confirmedAssignments = confirmedAssignments.toMutableMap()
        var unconfirmedAssignments = unconfirmedAssignments.toMutableMap()
        for (assignment in assignments) {
            val trigger =
                triggers.firstOrNull {
                    it.rules.any { rule -> rule.experiment.id == assignment.experimentId }
                } ?: continue

            val variantOption =
                trigger.rules
                    .flatMap {
                        it.experiment.variants.filter { variant -> variant.id == assignment.variantId }
                    }.firstOrNull() ?: continue

            confirmedAssignments[assignment.experimentId] = variantOption.toVariant()
            unconfirmedAssignments.remove(assignment.experimentId)
        }

        return AssignmentOutcome(
            confirmed = confirmedAssignments,
            unconfirmed = unconfirmedAssignments,
        )
    }

    fun getStaticPaywall(
        withId: String?,
        config: Config?,
        deviceLocale: String,
    ): Paywall? {
        val paywallId = withId
        if (paywallId == null || config == null) return null

        return if (config.locales.contains(deviceLocale)) {
            null
        } else {
            // Like iOS, an empty locale (or an empty first part) has no short locale.
            val shortLocale = deviceLocale.split("_").firstOrNull { it.isNotEmpty() } ?: return null
            if (shortLocale == "en" || !config.locales.contains(shortLocale)) {
                config.paywalls.firstOrNull { it.identifier == paywallId }
            } else {
                null
            }
        }
    }

    suspend fun getAllActiveTreatmentPaywallIds(
        triggers: Set<Trigger>,
        confirmedAssignments: Map<String, Experiment.Variant>,
        unconfirmedAssignments: Map<String, Experiment.Variant>,
        expressionEvaluator: ExpressionEvaluating,
    ): Set<String> {
        val triggerRulesPerCampaign = getRulesPerCampaign(triggers)

        // Initialize sets to keep track of all experiment IDs and the ones to be skipped
        val allExperimentIds = mutableSetOf<String>()
        val skippedExperimentIds = mutableSetOf<String>()

        // Loop through all the rules and check their preloading behavior
        triggerRulesPerCampaign.forEach { campaignRules ->
            allExperimentIds.addAll(campaignRules.map { it.experiment.id })
            val ifTrueRules = campaignRules
                .filter { it.preload.behavior == TriggerPreloadBehavior.IF_TRUE }

            val firstIfTrueMatch = ifTrueRules.firstOrNull {
                expressionEvaluator.evaluateExpression(
                    rule = it,
                    eventData = null,
                ) is TriggerRuleOutcome.Match
            }
            val skippedIfTrueRules = ifTrueRules.map { it.experiment.id }.filter { rule ->
                rule != firstIfTrueMatch?.experiment?.id
            }
            val skippedNeverRules = campaignRules.filter {
                it.preload.behavior == TriggerPreloadBehavior.NEVER
            }.map { it.experiment.id }
            skippedExperimentIds.addAll(skippedIfTrueRules + skippedNeverRules)
        }

        // Combine confirmed and unconfirmed assignments, keeping only the experiments
        // of the passed triggers and removing the skipped ones
        val mergedAssignments = (confirmedAssignments + unconfirmedAssignments)
            .filterKeys { it in allExperimentIds && it !in skippedExperimentIds }
        val preloadableVariants = mergedAssignments.values

        // Select only the variants that will result in a paywall
        val identifiers = mutableSetOf<String>()
        preloadableVariants.forEach { variant ->
            if (variant.type == Experiment.Variant.VariantType.TREATMENT && variant.paywallId != null) {
                identifiers.add(variant.paywallId)
            }
        }

        return identifiers
    }

    fun getActiveTreatmentPaywallIds(
        forTriggers: Set<Trigger>,
        confirmedAssignments: Map<ExperimentID, Experiment.Variant>,
        unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>,
    ): Set<String> {
        val triggers = forTriggers
        val mergedAssignments = confirmedAssignments + unconfirmedAssignments
        val groupedTriggerRules = getRulesPerCampaign(triggers)
        val triggerExperimentIds = groupedTriggerRules.flatMap { it.map { it.experiment.id } }

        val identifiers = mutableSetOf<String>()
        for (experimentId in triggerExperimentIds) {
            val variant = mergedAssignments[experimentId] ?: continue
            if (variant.type == Experiment.Variant.VariantType.TREATMENT) {
                variant.paywallId?.let {
                    identifiers.add(it)
                }
            }
        }
        return identifiers
    }

    fun getTriggersByEventName(from: Set<Trigger>): Map<String, Trigger> {
        val triggers = from
        return triggers.associateBy { it.eventName }
    }

    // Returns entitlements mapped by product ID. A product ID listed more than once gets the
    // entitlements of every listing, as on iOS.
    fun extractEntitlementsByProductId(from: List<ProductItem>): Map<String, Set<Entitlement>> =
        from
            .groupBy { it.fullProductId }
            .mapValues { (_, products) -> products.flatMap { it.entitlements }.toSet() }

    // Returns entitlements mapped by product ID for CrossplatformProduct, merging the
    // entitlements of a product ID listed more than once.
    fun extractEntitlementsByProductIdFromCrossplatform(from: List<CrossplatformProduct>): Map<String, Set<Entitlement>> =
        from
            .groupBy { it.fullProductId }
            .mapValues { (_, products) -> products.flatMap { it.entitlements }.toSet() }

    /**
     * The entitlements of each product in [config]: its legacy `products` and its `products_v3`,
     * merged so a product in both gets the entitlements of each.
     */
    fun extractAllEntitlementsByProductId(config: Config): Map<String, Set<Entitlement>> {
        val legacy = extractEntitlementsByProductId(config.products)
        val crossplatform =
            config.productsV3?.let { extractEntitlementsByProductIdFromCrossplatform(it) } ?: emptyMap()
        return (legacy.keys + crossplatform.keys).associateWith {
            legacy[it].orEmpty() + crossplatform[it].orEmpty()
        }
    }
}
